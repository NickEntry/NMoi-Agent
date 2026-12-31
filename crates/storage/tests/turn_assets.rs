//! 用户这一句 + 附件 + 请求回执，一次提交（B2）。
//!
//! 判据三条：
//!
//! 1. 成功时三样一起在（消息、附件行、请求回执），盘上文件也在；
//! 2. 同一个 `request_id` 再来一次不再插第二份用户消息；
//! 3. 附件解不开时整批失败——库里没有消息、没有附件行，盘上也没有半截文件。

use nmoi_core::clock::LogicalClock;
use nmoi_core::ids::{MessageId, SessionId};
use nmoi_core::message::{AtomicUnit, FilePart, ImagePart, Message, Role};
use nmoi_core::source::SourceTag;
use nmoi_storage::{OpenOutcome, Storage};

fn ready(path: &std::path::Path) -> Storage {
    match Storage::open(path).expect("open") {
        OpenOutcome::Ready(storage) => storage,
        OpenOutcome::Blocked(blocked) => panic!("被语义校验拦下: {:?}", blocked.report().issues),
    }
}

fn user_unit(session: SessionId, seq: u64, text: &str) -> AtomicUnit {
    let message = Message::text(
        MessageId::new(session, seq),
        Role::User,
        SourceTag::History,
        text,
        3,
        1_700_000_000_000 + seq as i64,
        LogicalClock::new(seq),
    );
    AtomicUnit::turn(message).unwrap()
}

fn image(data: &[u8]) -> ImagePart {
    ImagePart::new("image/png", nmoi_core::base64::encode(data))
}

fn file(name: &str, data: &[u8]) -> FilePart {
    FilePart {
        name: name.to_string(),
        mime: "text/plain".to_string(),
        data: nmoi_core::base64::encode(data),
    }
}

#[test]
fn user_turn_with_assets_commits_together() {
    let dir = tempfile::tempdir().unwrap();
    let mut storage = ready(&dir.path().join("nmoi.db"));
    let session = storage
        .create_conversation("一条带附件的话", "device-a", "default")
        .unwrap();
    let unit = user_unit(session, 1, "看看这两样");
    storage
        .append_user_turn_with_assets(
            session,
            &unit,
            &[image(b"png-bytes")],
            &[file("a.txt", b"hello")],
            Some("req-1"),
            1_700_000_000_001,
        )
        .expect("一次提交");

    let units = storage.load_units(session).unwrap();
    assert_eq!(units.len(), 1, "只有一条用户消息");
    let message = &units[0].messages[0];
    assert_eq!(message.content(), "看看这两样");
    assert_eq!(storage.attachments_for(&message.id).unwrap().len(), 1);
    assert_eq!(storage.files_for(&message.id).unwrap().len(), 1);
    assert!(
        storage.turn_request_saved("req-1").unwrap(),
        "请求回执要一起落"
    );
}

#[test]
fn same_request_id_does_not_duplicate_the_message() {
    let dir = tempfile::tempdir().unwrap();
    let mut storage = ready(&dir.path().join("nmoi.db"));
    let session = storage
        .create_conversation("重发同一份请求", "device-a", "default")
        .unwrap();
    let unit = user_unit(session, 1, "发一次");
    let first = storage
        .append_user_turn_with_assets(
            session,
            &unit,
            &[image(b"png-bytes")],
            &[],
            Some("req-2"),
            1_700_000_000_001,
        )
        .expect("第一次");
    assert!(first.is_ok());
    storage
        .append_user_turn_with_assets(
            session,
            &unit,
            &[image(b"png-bytes")],
            &[],
            Some("req-2"),
            1_700_000_000_002,
        )
        .expect("第二次不算错");

    let units = storage.load_units(session).unwrap();
    assert_eq!(units.len(), 1, "同一个 request_id 不该多出第二份");
    let message = &units[0].messages[0];
    assert_eq!(
        storage.attachments_for(&message.id).unwrap().len(),
        1,
        "附件也不该落两遍"
    );
}

#[test]
fn bad_attachment_leaves_nothing_behind() {
    let dir = tempfile::tempdir().unwrap();
    let mut storage = ready(&dir.path().join("nmoi.db"));
    let session = storage
        .create_conversation("坏附件", "device-a", "default")
        .unwrap();
    let unit = user_unit(session, 1, "这张图坏了");
    let broken = ImagePart {
        mime: "image/png".to_string(),
        data: "这不是 base64".to_string(),
        ..ImagePart::new("image/png", "")
    };
    let outcome = storage.append_user_turn_with_assets(
        session,
        &unit,
        &[image(b"png-bytes"), broken],
        &[],
        Some("req-3"),
        1_700_000_000_001,
    );
    assert!(outcome.is_err(), "解不开就该整批失败");
    assert!(
        storage.load_units(session).unwrap().is_empty(),
        "库里不该有半条消息"
    );
    assert!(
        !storage.turn_request_saved("req-3").unwrap(),
        "请求回执也不该落"
    );
    let images = storage.attachment_dir(session);
    let left = std::fs::read_dir(&images)
        .map(|rows| rows.filter_map(Result::ok).count())
        .unwrap_or(0);
    assert_eq!(left, 0, "先落盘的那张也要清掉");
}
