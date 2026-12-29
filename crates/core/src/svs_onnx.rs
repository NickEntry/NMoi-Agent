//! 唱歌引擎的 ONNX 那一半（D637）。
//!
//! 这一份把 `svs.rs` 里的确定性准备（配置、音素表、帧数、f0）接到 ONNX 运行时上：
//! 语言模型 → 方差（张力）→ 声学（mel）→ 声码器（波形）。形状与口径照
//! `erz0r/warble`（MIT，移植自 OpenUtau MIT）的 DiffSinger 渲染管线，**不抄它的
//! 音素化**——歌词→音素→音符在 `voice.rs` 已经做了。
//!
//! # 怎么找 ONNX 运行时
//!
//! `ort` 用 `load-dynamic`：不静态链接，运行时 `dlopen("libonnxruntime.so")`（或
//! `ORT_DYLIB_PATH`）。Android 上那个 .so 由 `onnxruntime-android` 的 AAR 带进 APK，
//! 界面在启动时用它的绝对路径调一次 [`OrtRunner::init`]。
//!
//! # 子模型
//!
//! 声库里带 `dsdur/dur.onnx` 就用时长模型（每个音素的相对帧数按音符自己的帧数缩放）；
//! 带 `dspitch/pitch.onnx` 就用音高模型（逐帧 midi 曲线）；缺哪一样就退回
//! `voice::phonemize` 的均分时长与音符网格音高。

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use ort::session::Session;
use ort::value::{DynValue, Tensor as OrtTensor};

use crate::svs::{
    padded_segments, parse_dsconfig, round_half_even, tone_to_freq, DsConfig, PhonemeTable,
    Segment, SvsAudio, SvsError, SvsRequest, HEAD_FRAMES, TAIL_FRAMES,
};

/// 送进 ONNX 图的一只张量。三种类型够这一条管线用（i64 / f32 / bool）。
#[derive(Debug, Clone, PartialEq)]
pub enum Tensor {
    I64 { shape: Vec<usize>, data: Vec<i64> },
    F32 { shape: Vec<usize>, data: Vec<f32> },
    Bool { shape: Vec<usize>, data: Vec<bool> },
}

impl Tensor {
    pub fn i64(shape: Vec<usize>, data: Vec<i64>) -> Self {
        Tensor::I64 { shape, data }
    }

    pub fn f32(shape: Vec<usize>, data: Vec<f32>) -> Self {
        Tensor::F32 { shape, data }
    }

    pub fn bool(shape: Vec<usize>, data: Vec<bool>) -> Self {
        Tensor::Bool { shape, data }
    }

    pub fn as_f32(&self) -> Option<&[f32]> {
        match self {
            Tensor::F32 { data, .. } => Some(data),
            _ => None,
        }
    }

    pub fn as_i64(&self) -> Option<&[i64]> {
        match self {
            Tensor::I64 { data, .. } => Some(data),
            _ => None,
        }
    }

    pub fn shape(&self) -> &[usize] {
        match self {
            Tensor::I64 { shape, .. } | Tensor::F32 { shape, .. } | Tensor::Bool { shape, .. } => {
                shape
            }
        }
    }
}

/// 一次推理要用的那个口子。`OrtRunner` 是真实现；单测给它一个假的。
pub trait OnnxRunner {
    /// 这个 ONNX 图要喂的输入名（**按图说话**：可选输入发不发由它决定）。
    fn input_names(&self, model: &Path) -> Result<Vec<String>, String>;

    /// 跑一次。返回 `输出名 → 张量`。
    fn run(
        &self,
        model: &Path,
        feeds: &[(&str, Tensor)],
    ) -> Result<HashMap<String, Tensor>, String>;
}

/// 用 `ort` 跑 ONNX 的实现。session 按路径缓存（一个声库里同一张图会被跑很多遍）。
pub struct OrtRunner {
    sessions: Mutex<HashMap<PathBuf, Arc<Session>>>,
}

impl Default for OrtRunner {
    fn default() -> Self {
        Self::new()
    }
}

impl OrtRunner {
    pub fn new() -> Self {
        Self {
            sessions: Mutex::new(HashMap::new()),
        }
    }

    /// 进程里共用的一份（session 按模型路径缓存——声库几百 MB，每次渲染重建太贵）。
    pub fn shared() -> &'static OrtRunner {
        static SHARED: std::sync::OnceLock<OrtRunner> = std::sync::OnceLock::new();
        SHARED.get_or_init(OrtRunner::new)
    }

    /// 告诉 `ort` 去哪儿找 ONNX 运行时（Android 上是 APK 的 `lib/arm64-v8a/libonnxruntime.so`）。
    ///
    /// 只能设一次（`ort` 的全局环境）；第二次调用直接返回 Ok。
    pub fn init(library: &str) -> Result<(), String> {
        static ONCE: std::sync::OnceLock<Result<(), String>> = std::sync::OnceLock::new();
        ONCE.get_or_init(|| {
            ort::init_from(library)
                .commit()
                .map(|_| ())
                .map_err(|error| format!("ONNX 运行时加载失败（{library}）：{error}"))
        })
        .clone()
    }

    fn session(&self, model: &Path) -> Result<Arc<Session>, String> {
        let key = model.to_path_buf();
        if let Ok(map) = self.sessions.lock() {
            if let Some(session) = map.get(&key) {
                return Ok(Arc::clone(session));
            }
        }
        let session = Session::builder()
            .map_err(|error| format!("建不了 ONNX 会话：{error}"))?
            .commit_from_file(model)
            .map_err(|error| format!("打不开模型 {}：{error}", model.display()))?;
        let session = Arc::new(session);
        if let Ok(mut map) = self.sessions.lock() {
            map.insert(key, Arc::clone(&session));
        }
        Ok(session)
    }
}

impl OnnxRunner for OrtRunner {
    fn input_names(&self, model: &Path) -> Result<Vec<String>, String> {
        let bytes =
            std::fs::read(model).map_err(|error| format!("读不了 {}：{error}", model.display()))?;
        onnx_input_names(&bytes)
    }

    fn run(
        &self,
        model: &Path,
        feeds: &[(&str, Tensor)],
    ) -> Result<HashMap<String, Tensor>, String> {
        let session = self.session(model)?;
        let mut inputs: Vec<(String, DynValue)> = Vec::with_capacity(feeds.len());
        for (name, tensor) in feeds {
            let shape: Vec<i64> = tensor.shape().iter().map(|size| *size as i64).collect();
            let value: DynValue = match tensor {
                Tensor::I64 { data, .. } => {
                    OrtTensor::from_array((shape, data.clone())).map(|tensor| tensor.into_dyn())
                }
                Tensor::F32 { data, .. } => {
                    OrtTensor::from_array((shape, data.clone())).map(|tensor| tensor.into_dyn())
                }
                Tensor::Bool { data, .. } => {
                    OrtTensor::from_array((shape, data.clone())).map(|tensor| tensor.into_dyn())
                }
            }
            .map_err(|error| format!("输入 `{name}` 建不出来：{error}"))?;
            inputs.push((name.to_string(), value));
        }
        let outputs = session
            .run(inputs)
            .map_err(|error| format!("{} 跑不起来：{error}", model.display()))?;
        let mut out = HashMap::new();
        for name in outputs.keys() {
            let value = &outputs[name];
            out.insert(name.to_string(), extract_tensor(value)?);
        }
        Ok(out)
    }
}

fn extract_tensor(value: &DynValue) -> Result<Tensor, String> {
    if let Ok(view) = value.try_extract_tensor::<f32>() {
        let shape: Vec<usize> = view.shape().to_vec();
        return Ok(Tensor::f32(shape, view.iter().copied().collect()));
    }
    if let Ok(view) = value.try_extract_tensor::<i64>() {
        let shape: Vec<usize> = view.shape().to_vec();
        return Ok(Tensor::i64(shape, view.iter().copied().collect()));
    }
    if let Ok(view) = value.try_extract_tensor::<bool>() {
        let shape: Vec<usize> = view.shape().to_vec();
        return Ok(Tensor::bool(shape, view.iter().copied().collect()));
    }
    Err("输出张量的类型不是 f32 / i64 / bool".to_string())
}

// ------------------------------------------------------------ ONNX 文件里的输入名
//
// `ort` 的 rc.9 没有公开"这个图有哪些输入"的接口（它只在建会话时自己读一遍）。
// 可选输入发不发要看图（`dsconfig` 的开关与图不一致时，多喂一个就报错），所以这里
// 直接读 ONNX 文件：它就是 protobuf，只要 `ModelProto.graph` 里 `input` 的名字，
// 再减掉 `initializer`（老模型会把权重也列成 input）。

fn pb_varint(data: &[u8], pos: &mut usize) -> Option<u64> {
    let mut result = 0u64;
    let mut shift = 0;
    while *pos < data.len() && shift < 64 {
        let byte = data[*pos];
        *pos += 1;
        result |= u64::from(byte & 0x7f) << shift;
        if byte & 0x80 == 0 {
            return Some(result);
        }
        shift += 7;
    }
    None
}

/// 读一个字段：返回 `(字段号, 长度分隔的载荷)`。其它 wire type 只跳过。
fn pb_next<'a>(data: &'a [u8], pos: &mut usize) -> Option<(u64, Option<&'a [u8]>)> {
    if *pos >= data.len() {
        return None;
    }
    let key = pb_varint(data, pos)?;
    let field = key >> 3;
    let wire = key & 0x7;
    match wire {
        0 => {
            pb_varint(data, pos)?;
            Some((field, None))
        }
        1 => {
            *pos = pos.checked_add(8)?;
            if *pos > data.len() {
                return None;
            }
            Some((field, None))
        }
        2 => {
            let len = pb_varint(data, pos)? as usize;
            let end = pos.checked_add(len)?;
            if end > data.len() {
                return None;
            }
            let payload = &data[*pos..end];
            *pos = end;
            Some((field, Some(payload)))
        }
        5 => {
            *pos = pos.checked_add(4)?;
            if *pos > data.len() {
                return None;
            }
            Some((field, None))
        }
        _ => None,
    }
}

fn pb_string_field(data: &[u8], want: u64) -> Option<String> {
    let mut pos = 0;
    while let Some((field, payload)) = pb_next(data, &mut pos) {
        if field == want {
            return payload.and_then(|bytes| std::str::from_utf8(bytes).ok().map(str::to_string));
        }
    }
    None
}

/// 从 ONNX 字节里读 `graph.input` 的名字（去掉 initializer 那些）。
pub fn onnx_input_names(bytes: &[u8]) -> Result<Vec<String>, String> {
    let mut pos = 0;
    let mut graph: Option<&[u8]> = None;
    while let Some((field, payload)) = pb_next(bytes, &mut pos) {
        if field == 7 {
            graph = payload;
            break;
        }
    }
    let graph = graph.ok_or_else(|| "ONNX 文件里没有 graph".to_string())?;
    let mut inputs = Vec::new();
    let mut initializers = HashSet::new();
    let mut pos = 0;
    while let Some((field, payload)) = pb_next(graph, &mut pos) {
        match field {
            5 => {
                if let Some(init) = payload {
                    if let Some(name) = pb_string_field(init, 8) {
                        initializers.insert(name);
                    }
                }
            }
            11 => {
                if let Some(info) = payload {
                    if let Some(name) = pb_string_field(info, 1) {
                        inputs.push(name);
                    }
                }
            }
            _ => {}
        }
    }
    Ok(inputs
        .into_iter()
        .filter(|name| !initializers.contains(name))
        .collect())
}

// ------------------------------------------------------------ 渲染管线

/// 用 [runner] 把一次请求渲染成 wav。
///
/// 有 `dsdur` / `dspitch` 子模型就用它们（时长按音符缩放、音高曲线按帧取）；
/// 没有就退回均分时长与音符网格音高。
pub fn render(runner: &dyn OnnxRunner, request: &SvsRequest) -> Result<SvsAudio, SvsError> {
    let bank = &request.bank_dir;
    let config = read_config(&bank.join("dsconfig.yaml"))?;
    let table = load_phonemes(&bank.join(&config.phonemes))?;
    let mut segments = padded_segments(&request.notes);
    if segments.len() <= 2 || request.notes.is_empty() {
        return Err(SvsError::Bank("没有可唱的音符".to_string()));
    }
    let mut tokens = Vec::with_capacity(segments.len());
    for segment in &segments {
        let id = table
            .id(&segment.phoneme)
            .ok_or_else(|| SvsError::Phoneme(segment.phoneme.clone()))?;
        tokens.push(i64::from(id));
    }
    let token_count = segments.len();
    let groups = note_groups(&segments);

    // 音符网格：每个音符自己的 midi；SP 段跟最近的那个音符（先向前找，找不到向后找）。
    let note_midi_of = |segments: &[Segment], index: usize| -> f64 {
        let segment = &segments[index];
        if segment.note >= 0 {
            request.notes[segment.note as usize].midi as f64
        } else {
            let previous = segments[..index].iter().rev().find(|s| s.note >= 0);
            let next = segments[index..].iter().find(|s| s.note >= 0);
            previous
                .or(next)
                .map(|s| request.notes[s.note as usize].midi as f64)
                .unwrap_or(60.0)
        }
    };

    // 语言模型（encoder_out）：声学、方差、时长与音高模型都要它。
    let linguistic_path = linguistic_path(bank, &config)?;
    let linguistic_names = runner
        .input_names(&linguistic_path)
        .map_err(SvsError::Backend)?;
    let mut durations: Vec<i64> = segments
        .iter()
        .map(|segment| segment.frames as i64)
        .collect();
    let (word_div, word_dur) = note_word_division(&groups, &durations, token_count);
    let mut linguistic_feeds: Vec<(&str, Tensor)> = Vec::new();
    linguistic_feeds.push(("tokens", Tensor::i64(vec![1, token_count], tokens.clone())));
    if linguistic_names.iter().any(|name| name == "word_div") {
        linguistic_feeds.push((
            "word_div",
            Tensor::i64(vec![1, word_div.len()], word_div.clone()),
        ));
        linguistic_feeds.push((
            "word_dur",
            Tensor::i64(vec![1, word_dur.len()], word_dur.clone()),
        ));
    } else {
        linguistic_feeds.push((
            "ph_dur",
            Tensor::i64(vec![1, token_count], durations.clone()),
        ));
    }
    let linguistic = runner
        .run(&linguistic_path, &linguistic_feeds)
        .map_err(SvsError::Backend)?;
    let encoder_out = linguistic
        .get("encoder_out")
        .cloned()
        .ok_or_else(|| SvsError::Backend("语言模型没有 encoder_out".to_string()))?;
    let x_masks = linguistic
        .get("x_masks")
        .cloned()
        .unwrap_or_else(|| Tensor::bool(vec![1, token_count], vec![false; token_count]));

    // 时长模型（`dsdur`）：预测每个音素的相对帧数，按音符自己的帧数缩放。
    if let Some(model) = submodel(bank, "dsdur", "dur") {
        let sub_cfg = read_config_optional(&bank.join("dsdur").join("dsconfig.yaml"));
        let hidden = sub_cfg.hidden_size.max(1);
        let speaker = speaker_embed(&bank.join("dsdur"), &sub_cfg, hidden)?;
        let mut spk_flat = Vec::with_capacity(token_count * hidden);
        for _ in 0..token_count {
            spk_flat.extend_from_slice(&speaker);
        }
        let ph_midi: Vec<i64> = (0..segments.len())
            .map(|index| note_midi_of(&segments, index).round() as i64)
            .collect();
        let names = runner.input_names(&model).map_err(SvsError::Backend)?;
        let has = |name: &str| names.iter().any(|item| item == name);
        let mut feeds: Vec<(&str, Tensor)> = vec![
            ("encoder_out", encoder_out.clone()),
            ("x_masks", x_masks.clone()),
            ("ph_midi", Tensor::i64(vec![1, token_count], ph_midi)),
        ];
        if has("word_div") {
            feeds.push((
                "word_div",
                Tensor::i64(vec![1, word_div.len()], word_div.clone()),
            ));
            feeds.push((
                "word_dur",
                Tensor::i64(vec![1, word_dur.len()], word_dur.clone()),
            ));
        }
        if has("spk_embed") {
            feeds.push((
                "spk_embed",
                Tensor::f32(vec![1, token_count, hidden], spk_flat),
            ));
        }
        let out = runner.run(&model, &feeds).map_err(SvsError::Backend)?;
        let pred = out
            .values()
            .find_map(|tensor| tensor.as_f32())
            .ok_or_else(|| SvsError::Backend("时长模型没有 f32 输出".to_string()))?;
        if pred.len() >= token_count {
            let mut next = durations.clone();
            for (start, end) in &groups {
                let note = segments[*start].note;
                if note < 0 {
                    continue;
                }
                let target = request.notes[note as usize].frames;
                let values: Vec<f64> = pred[*start..*end].iter().map(|v| *v as f64).collect();
                let scaled = rescale_group(&values, target);
                for (offset, frames) in scaled.into_iter().enumerate() {
                    next[start + offset] = frames as i64;
                }
            }
            durations = next;
        }
    }
    for (segment, frames) in segments.iter_mut().zip(durations.iter()) {
        segment.frames = *frames as usize;
    }
    let total_frames: usize = segments.iter().map(|segment| segment.frames).sum();
    if total_frames == 0 {
        return Err(SvsError::Bank("音符的总帧数是 0".to_string()));
    }

    // 音符网格音高（没有 `dspitch` 时就用它）。
    let mut frame_midi: Vec<f64> = Vec::with_capacity(total_frames);
    for (index, segment) in segments.iter().enumerate() {
        let midi = note_midi_of(&segments, index);
        for _ in 0..segment.frames {
            frame_midi.push(midi);
        }
    }

    // 音高模型（`dspitch`）：出逐帧的 midi 曲线。
    if let Some(model) = submodel(bank, "dspitch", "pitch") {
        let sub_cfg = read_config_optional(&bank.join("dspitch").join("dsconfig.yaml"));
        let hidden = sub_cfg.hidden_size.max(1);
        let speaker = speaker_embed(&bank.join("dspitch"), &sub_cfg, hidden)?;
        let mut spk_flat = Vec::with_capacity(total_frames * hidden);
        for _ in 0..total_frames {
            spk_flat.extend_from_slice(&speaker);
        }
        let mut note_midi: Vec<f32> = Vec::with_capacity(request.notes.len() + 2);
        let mut note_dur: Vec<i64> = Vec::with_capacity(request.notes.len() + 2);
        note_midi.push(request.notes[0].midi as f32);
        note_dur.push(HEAD_FRAMES as i64);
        for note in &request.notes {
            note_midi.push(note.midi as f32);
            note_dur.push(note.frames as i64);
        }
        let last = request.notes.last().expect("已经检查过非空");
        note_midi.push(last.midi as f32);
        note_dur.push(TAIL_FRAMES as i64);
        let names = runner.input_names(&model).map_err(SvsError::Backend)?;
        let has = |name: &str| names.iter().any(|item| item == name);
        let mut feeds: Vec<(&str, Tensor)> = vec![
            ("encoder_out", encoder_out.clone()),
            (
                "ph_dur",
                Tensor::i64(vec![1, token_count], durations.clone()),
            ),
            (
                "note_midi",
                Tensor::f32(vec![1, note_midi.len()], note_midi),
            ),
            ("note_dur", Tensor::i64(vec![1, note_dur.len()], note_dur)),
            (
                "pitch",
                Tensor::f32(vec![1, total_frames], vec![60.0; total_frames]),
            ),
            (
                "retake",
                Tensor::bool(vec![1, total_frames], vec![true; total_frames]),
            ),
        ];
        if has("spk_embed") {
            feeds.push((
                "spk_embed",
                Tensor::f32(vec![1, total_frames, hidden], spk_flat),
            ));
        }
        if has("steps") {
            feeds.push(("steps", Tensor::i64(Vec::new(), vec![10])));
        }
        if has("depth") {
            feeds.push(("depth", Tensor::f32(Vec::new(), vec![1.0])));
        }
        if has("expr") {
            feeds.push((
                "expr",
                Tensor::f32(vec![1, total_frames], vec![1.0; total_frames]),
            ));
        }
        let out = runner.run(&model, &feeds).map_err(SvsError::Backend)?;
        if let Some(pred) = out.values().find_map(|tensor| tensor.as_f32()) {
            if pred.len() >= total_frames {
                frame_midi = pred.iter().take(total_frames).map(|v| *v as f64).collect();
            }
        }
    }

    let f0: Vec<f32> = frame_midi
        .iter()
        .map(|midi| tone_to_freq(*midi) as f32)
        .collect();

    // 声学模型的说话人嵌入（`speakers[0]`）。
    let hidden = config.hidden_size.max(1);
    let speaker = speaker_embed(bank, &config, hidden)?;
    let mut spk_flat = Vec::with_capacity(total_frames * hidden);
    for _ in 0..total_frames {
        spk_flat.extend_from_slice(&speaker);
    }
    let spk_embed = Tensor::f32(vec![1, total_frames, hidden], spk_flat.clone());

    // 方差模型（张力）：声学图要 tension 时才算。
    let acoustic_path = acoustic_path(bank, &config)?;
    let acoustic_names = runner
        .input_names(&acoustic_path)
        .map_err(SvsError::Backend)?;
    let mut tension = vec![0.0_f32; total_frames];
    if acoustic_names.iter().any(|name| name == "tension") {
        tension = variance_tension(
            runner,
            bank,
            &encoder_out,
            &durations,
            &frame_midi,
            total_frames,
        )?;
    }

    // 声学：mel。
    let mut acoustic_feeds: Vec<(&str, Tensor)> = vec![
        ("tokens", Tensor::i64(vec![1, token_count], tokens.clone())),
        (
            "durations",
            Tensor::i64(vec![1, token_count], durations.clone()),
        ),
        ("f0", Tensor::f32(vec![1, total_frames], f0.clone())),
    ];
    let has = |name: &str| acoustic_names.iter().any(|item| item == name);
    if has("tension") {
        acoustic_feeds.push(("tension", Tensor::f32(vec![1, total_frames], tension)));
    }
    if has("gender") {
        acoustic_feeds.push((
            "gender",
            Tensor::f32(vec![1, total_frames], vec![0.0; total_frames]),
        ));
    }
    if has("velocity") {
        acoustic_feeds.push((
            "velocity",
            Tensor::f32(vec![1, total_frames], vec![1.0; total_frames]),
        ));
    }
    if has("spk_embed") {
        acoustic_feeds.push(("spk_embed", spk_embed.clone()));
    }
    let depth = if config.use_variable_depth {
        request.depth.clamp(0.0, config.max_depth.max(0.0).min(1.0))
    } else {
        1.0
    };
    let steps = request.steps.max(1) as i64;
    if has("depth") {
        // 标量：shape 空、一个值。
        acoustic_feeds.push(("depth", Tensor::f32(Vec::new(), vec![depth as f32])));
    }
    if has("steps") {
        acoustic_feeds.push(("steps", Tensor::i64(Vec::new(), vec![steps])));
    }
    let acoustic = runner
        .run(&acoustic_path, &acoustic_feeds)
        .map_err(SvsError::Backend)?;
    let mel = acoustic
        .get("mel")
        .cloned()
        .ok_or_else(|| SvsError::Backend("声学模型没有 mel".to_string()))?;
    let mut mel_values = mel
        .as_f32()
        .ok_or_else(|| SvsError::Backend("mel 不是 f32".to_string()))?
        .to_vec();

    // 声码器：mel + f0 → 波形。
    let vocoder = load_vocoder(bank, &config)?;
    let scale = mel_base_scale(&config.mel_base, &vocoder.mel_base);
    if (scale - 1.0).abs() > 1e-6 {
        for value in &mut mel_values {
            *value *= scale;
        }
    }
    let mel_shape = mel.shape().to_vec();
    let vocoder_feeds: Vec<(&str, Tensor)> = vec![
        ("mel", Tensor::f32(mel_shape, mel_values)),
        ("f0", Tensor::f32(vec![1, total_frames], f0)),
    ];
    let wave = runner
        .run(&vocoder.model, &vocoder_feeds)
        .map_err(SvsError::Backend)?;
    let samples = wave
        .values()
        .find_map(|tensor| tensor.as_f32().map(|data| data.to_vec()))
        .ok_or_else(|| SvsError::Backend("声码器没有波形输出".to_string()))?;
    let wav = crate::audio::Wav {
        sample_rate: vocoder.sample_rate,
        channels: 1,
        samples,
    };
    let duration_ms = (wav.samples.len() as u64 * 1000) / u64::from(wav.sample_rate.max(1));
    Ok(SvsAudio {
        wav: crate::audio::encode_wav(&wav),
        sample_rate: wav.sample_rate,
        duration_ms,
    })
}

/// 每个音符占哪几个 token（头尾 SP 不在里面）。
fn note_groups(segments: &[Segment]) -> Vec<(usize, usize)> {
    let mut out = Vec::new();
    let mut current: Option<(i32, usize)> = None;
    for (index, segment) in segments.iter().enumerate() {
        if segment.note < 0 {
            if let Some((_, start)) = current.take() {
                out.push((start, index));
            }
            continue;
        }
        match current {
            Some((note, _)) if note == segment.note => {}
            Some((_, start)) => {
                out.push((start, index));
                current = Some((segment.note, index));
            }
            None => current = Some((segment.note, index)),
        }
    }
    if let Some((_, start)) = current {
        out.push((start, segments.len()));
    }
    out
}

/// 语言模型要的 `word_div` / `word_dur`：每个音符算一个词，头尾 SP 并进首尾那个词。
fn note_word_division(
    groups: &[(usize, usize)],
    durations: &[i64],
    token_count: usize,
) -> (Vec<i64>, Vec<i64>) {
    if groups.is_empty() {
        return (vec![token_count as i64], vec![durations.iter().sum()]);
    }
    let mut div = Vec::with_capacity(groups.len());
    let mut dur = Vec::with_capacity(groups.len());
    for (index, (start, end)) in groups.iter().enumerate() {
        let (from, to) = if index == 0 {
            (0, *end)
        } else if index == groups.len() - 1 {
            (*start, token_count)
        } else {
            (*start, *end)
        };
        div.push((to - from) as i64);
        dur.push(durations[from..to].iter().sum());
    }
    (div, dur)
}

/// 把模型预测的相对时长缩放到这个音符的帧数（累计取整，总和正好等于 `target`）。
fn rescale_group(values: &[f64], target: usize) -> Vec<usize> {
    if values.is_empty() {
        return Vec::new();
    }
    let sum: f64 = values.iter().map(|v| if *v > 0.0 { *v } else { 0.0 }).sum();
    if sum <= 0.0 {
        let each = target / values.len();
        let mut out = vec![each; values.len()];
        for item in out.iter_mut().take(target % values.len()) {
            *item += 1;
        }
        return out;
    }
    let scale = target as f64 / sum;
    let mut out = Vec::with_capacity(values.len());
    let mut acc = 0.0_f64;
    let mut prev = 0_i64;
    for value in values {
        let v = if *value > 0.0 { *value } else { 0.0 };
        acc += v * scale;
        let frame = round_half_even(acc);
        out.push((frame - prev).max(0) as usize);
        prev = frame;
    }
    out
}

fn read_config(path: &Path) -> Result<DsConfig, SvsError> {
    let text = std::fs::read_to_string(path)
        .map_err(|error| SvsError::Bank(format!("读不了 {}：{error}", path.display())))?;
    Ok(parse_dsconfig(&text))
}

fn load_phonemes(path: &Path) -> Result<PhonemeTable, SvsError> {
    let text = std::fs::read_to_string(path)
        .map_err(|error| SvsError::Bank(format!("读不了音素表 {}：{error}", path.display())))?;
    if path
        .extension()
        .map(|ext| ext.eq_ignore_ascii_case("json"))
        .unwrap_or(false)
    {
        PhonemeTable::from_json(&text).map_err(SvsError::Bank)
    } else {
        Ok(PhonemeTable::from_txt(&text))
    }
}

fn acoustic_path(bank: &Path, config: &DsConfig) -> Result<PathBuf, SvsError> {
    let relative = config
        .acoustic
        .clone()
        .unwrap_or_else(|| "dsmain/acoustic.onnx".to_string());
    let path = bank.join(relative);
    if path.is_file() {
        Ok(path)
    } else {
        Err(SvsError::ModelMissing(path.display().to_string()))
    }
}

fn linguistic_path(bank: &Path, config: &DsConfig) -> Result<PathBuf, SvsError> {
    // `dsvariance/dsconfig.yaml` 里写着 `linguistic: ../dsmain/linguistic.onnx`；
    // 没有那一份就按 dsmain 的约定找。
    let variance_cfg = bank.join("dsvariance").join("dsconfig.yaml");
    if let Ok(text) = std::fs::read_to_string(variance_cfg) {
        if let Some(path) = linguistic_from_config(&text, &bank.join("dsvariance")) {
            if path.is_file() {
                return Ok(path);
            }
        }
    }
    if config.linguistic.is_some() {
        if let Some(path) = config.linguistic.as_ref().map(|p| bank.join(p)) {
            if path.is_file() {
                return Ok(path);
            }
        }
    }
    let fallback = bank.join("dsmain").join("linguistic.onnx");
    if fallback.is_file() {
        Ok(fallback)
    } else {
        Err(SvsError::ModelMissing(fallback.display().to_string()))
    }
}

/// 子模型配置里的 `linguistic` 是相对**子模型目录**的路径（`../dsmain/linguistic.onnx`）。
fn linguistic_from_config(text: &str, base: &Path) -> Option<PathBuf> {
    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("linguistic:") {
            let value = rest.trim().trim_matches('"').trim_matches('\'');
            if !value.is_empty() {
                return Some(base.join(value));
            }
        }
    }
    None
}

fn variance_tension(
    runner: &dyn OnnxRunner,
    bank: &Path,
    encoder_out: &Tensor,
    durations: &[i64],
    frame_midi: &[f64],
    total_frames: usize,
) -> Result<Vec<f32>, SvsError> {
    let variance_dir = bank.join("dsvariance");
    let cfg_path = variance_dir.join("dsconfig.yaml");
    if !cfg_path.is_file() {
        return Ok(vec![0.0; total_frames]);
    }
    let variance_cfg_text = std::fs::read_to_string(&cfg_path)
        .map_err(|error| SvsError::Bank(format!("读不了 {}：{error}", cfg_path.display())))?;
    let variance_cfg = parse_dsconfig(&variance_cfg_text);
    let model = variance_dir.join("variance.onnx");
    if !model.is_file() {
        return Ok(vec![0.0; total_frames]);
    }
    let hidden = variance_cfg.hidden_size.max(1);
    // 方差子模型的 `speakers` 是相对**它自己那个目录**的（`../dsmain/embeds/...`）。
    let speaker = speaker_embed(&variance_dir, &variance_cfg, hidden)?;
    let mut spk_flat = Vec::with_capacity(total_frames * hidden);
    for _ in 0..total_frames {
        spk_flat.extend_from_slice(&speaker);
    }
    let pitch: Vec<f32> = frame_midi.iter().map(|midi| *midi as f32).collect();
    let names = runner.input_names(&model).map_err(SvsError::Backend)?;
    let has = |name: &str| names.iter().any(|item| item == name);
    let mut feeds: Vec<(&str, Tensor)> = vec![
        ("encoder_out", encoder_out.clone()),
        (
            "ph_dur",
            Tensor::i64(vec![1, durations.len()], durations.to_vec()),
        ),
        ("pitch", Tensor::f32(vec![1, total_frames], pitch)),
    ];
    if has("tension") {
        feeds.push((
            "tension",
            Tensor::f32(vec![1, total_frames], vec![0.0; total_frames]),
        ));
    }
    if has("retake") {
        feeds.push((
            "retake",
            Tensor::bool(vec![1, total_frames, 1], vec![true; total_frames]),
        ));
    }
    if has("spk_embed") {
        feeds.push((
            "spk_embed",
            Tensor::f32(vec![1, total_frames, hidden], spk_flat),
        ));
    }
    let steps = 20_i64;
    if has("steps") {
        feeds.push(("steps", Tensor::i64(Vec::new(), vec![steps])));
    }
    if has("depth") {
        if variance_cfg.use_continuous_acceleration {
            feeds.push(("depth", Tensor::f32(Vec::new(), vec![1.0])));
        } else {
            feeds.push(("depth", Tensor::i64(Vec::new(), vec![1000])));
        }
    }
    let out = runner.run(&model, &feeds).map_err(SvsError::Backend)?;
    let values = out
        .get("tension_pred")
        .and_then(|tensor| tensor.as_f32())
        .ok_or_else(|| SvsError::Backend("方差模型没有 tension_pred".to_string()))?;
    Ok(values
        .iter()
        .take(total_frames)
        .map(|value| value.clamp(-10.0, 10.0))
        .collect())
}

fn speaker_embed(bank: &Path, config: &DsConfig, hidden: usize) -> Result<Vec<f32>, SvsError> {
    let Some(first) = config.speakers.first() else {
        return Ok(vec![0.0; hidden]);
    };
    let path = bank.join(format!("{first}.emb"));
    let bytes = std::fs::read(&path)
        .map_err(|error| SvsError::Bank(format!("读不了说话人嵌入 {}：{error}", path.display())))?;
    let mut values = Vec::with_capacity(bytes.len() / 4);
    for chunk in bytes.chunks_exact(4) {
        values.push(f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
    }
    if values.len() < hidden {
        return Err(SvsError::Bank(format!(
            "{} 只有 {} 个 float，要 {hidden} 个",
            path.display(),
            values.len()
        )));
    }
    values.truncate(hidden);
    Ok(values)
}

struct Vocoder {
    model: PathBuf,
    sample_rate: u32,
    mel_base: String,
}

fn load_vocoder(bank: &Path, config: &DsConfig) -> Result<Vocoder, SvsError> {
    let dir = bank.join("dsvocoder");
    let yaml_path = dir.join("vocoder.yaml");
    let text = std::fs::read_to_string(&yaml_path)
        .map_err(|error| SvsError::Bank(format!("读不了 {}：{error}", yaml_path.display())))?;
    let mut model = "model.onnx".to_string();
    let mut sample_rate = config.sample_rate;
    let mut mel_base = "10".to_string();
    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("model:") {
            let value = rest.trim().trim_matches('"').trim_matches('\'');
            if !value.is_empty() {
                model = value.to_string();
            }
        } else if let Some(rest) = trimmed.strip_prefix("sample_rate:") {
            if let Ok(value) = rest.trim().parse() {
                sample_rate = value;
            }
        } else if let Some(rest) = trimmed.strip_prefix("mel_base:") {
            let value = rest.trim().trim_matches('"').trim_matches('\'');
            if !value.is_empty() {
                mel_base = value.to_string();
            }
        }
    }
    let path = dir.join(model);
    if !path.is_file() {
        return Err(SvsError::ModelMissing(path.display().to_string()));
    }
    Ok(Vocoder {
        model: path,
        sample_rate,
        mel_base,
    })
}

fn mel_base_scale(acoustic: &str, vocoder: &str) -> f32 {
    if acoustic.eq_ignore_ascii_case(vocoder) {
        return 1.0;
    }
    match (acoustic, vocoder) {
        ("10", "e") => std::f32::consts::LN_10,
        ("e", "10") => std::f32::consts::LOG10_E,
        _ => 1.0,
    }
}

/// 子模型路径：`<bank>/<dir>/dsconfig.yaml` 里的 `key: <file>`（相对子模型目录）；
/// 没有那一份就按默认文件名找（`dur.onnx` / `pitch.onnx`）。
fn submodel(bank: &Path, dir: &str, key: &str) -> Option<PathBuf> {
    let base = bank.join(dir);
    let default = match key {
        "dur" => "dur.onnx",
        _ => "pitch.onnx",
    };
    let mut name = default.to_string();
    if let Ok(text) = std::fs::read_to_string(base.join("dsconfig.yaml")) {
        if let Some(value) = yaml_scalar(&text, key) {
            name = value;
        }
    }
    let path = base.join(name);
    path.is_file().then_some(path)
}

fn yaml_scalar(text: &str, key: &str) -> Option<String> {
    let prefix = format!("{key}:");
    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix(&prefix) {
            let value = rest.trim().trim_matches('"').trim_matches('\'');
            if !value.is_empty() {
                return Some(value.to_string());
            }
        }
    }
    None
}

fn read_config_optional(path: &Path) -> DsConfig {
    std::fs::read_to_string(path)
        .map(|text| parse_dsconfig(&text))
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 一个假的 ONNX 文件：只有 `ModelProto.graph`，graph 里两个 input（其中一个同时是
    /// initializer）与一个 initializer。
    fn tiny_onnx() -> Vec<u8> {
        fn varint(mut value: u64, out: &mut Vec<u8>) {
            while value >= 0x80 {
                out.push((value as u8 & 0x7f) | 0x80);
                value >>= 7;
            }
            out.push(value as u8);
        }
        fn field(number: u64, payload: &[u8]) -> Vec<u8> {
            let mut out = Vec::new();
            varint((number << 3) | 2, &mut out);
            varint(payload.len() as u64, &mut out);
            out.extend_from_slice(payload);
            out
        }
        fn string_field(number: u64, text: &str) -> Vec<u8> {
            field(number, text.as_bytes())
        }
        let mut graph = Vec::new();
        // 一个 input：名字 tokens
        let mut input = string_field(1, "tokens");
        input.extend_from_slice(&string_field(1, "tokens"));
        graph.extend_from_slice(&field(11, &input));
        // 一个 input：名字 weight（同时是 initializer）
        graph.extend_from_slice(&field(11, &string_field(1, "weight")));
        // initializer：名字 weight
        graph.extend_from_slice(&field(5, &string_field(8, "weight")));
        // 另一个 input：名字 durations
        graph.extend_from_slice(&field(11, &string_field(1, "durations")));
        field(7, &graph)
    }

    #[test]
    fn onnx_input_names_skip_initializers() {
        let names = onnx_input_names(&tiny_onnx()).unwrap();
        assert_eq!(names, vec!["tokens".to_string(), "durations".to_string()]);
    }

    #[test]
    fn note_word_division_covers_every_token() {
        // 头 SP + 音符1（2 个音素）+ 音符2（2 个音素）+ 尾 SP
        let segments = vec![
            Segment {
                phoneme: "SP".into(),
                frames: 8,
                note: -1,
            },
            Segment {
                phoneme: "l".into(),
                frames: 10,
                note: 0,
            },
            Segment {
                phoneme: "aa".into(),
                frames: 10,
                note: 0,
            },
            Segment {
                phoneme: "l".into(),
                frames: 10,
                note: 1,
            },
            Segment {
                phoneme: "aa".into(),
                frames: 10,
                note: 1,
            },
            Segment {
                phoneme: "SP".into(),
                frames: 8,
                note: -1,
            },
        ];
        let groups = note_groups(&segments);
        assert_eq!(groups, vec![(1, 3), (3, 5)]);
        let durations: Vec<i64> = segments.iter().map(|s| s.frames as i64).collect();
        let (div, dur) = note_word_division(&groups, &durations, segments.len());
        assert_eq!(div, vec![3, 3], "头 SP 并进第一个词、尾 SP 并进最后一个");
        assert_eq!(div.iter().sum::<i64>(), segments.len() as i64);
        assert_eq!(dur, vec![28, 28]);
    }

    #[test]
    fn rescale_group_hits_the_note_frames() {
        let scaled = rescale_group(&[1.0, 2.0, 3.0], 12);
        assert_eq!(scaled.iter().sum::<usize>(), 12);
        assert_eq!(scaled, vec![2, 4, 6]);
        let skewed = rescale_group(&[0.2, 5.0, 0.2], 10);
        assert_eq!(skewed.iter().sum::<usize>(), 10);
        assert_eq!(rescale_group(&[0.0, 0.0], 5).iter().sum::<usize>(), 5);
    }

    #[test]
    fn submodel_reads_the_file_name_from_the_config() {
        let dir = std::env::temp_dir().join(format!("nmoi-svs-sub-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let sub = dir.join("dsdur");
        std::fs::create_dir_all(&sub).unwrap();
        std::fs::write(sub.join("my_dur.onnx"), b"x").unwrap();
        std::fs::write(sub.join("dsconfig.yaml"), "dur: my_dur.onnx\n").unwrap();
        assert_eq!(
            submodel(&dir, "dsdur", "dur"),
            Some(sub.join("my_dur.onnx"))
        );
        assert_eq!(submodel(&dir, "dspitch", "pitch"), None);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// 真的 ONNX 运行时只在有 `ORT_DYLIB_PATH` 时才测（CI 没有那个 .so）。
    /// 跑起来要一份声库（`NMOI_SVS_BANK`）——本地那份 506 MB 不进仓库。
    #[test]
    fn render_with_real_onnx_runtime() {
        let Some(library) = std::env::var("ORT_DYLIB_PATH")
            .ok()
            .filter(|v| !v.is_empty())
        else {
            return;
        };
        let Some(bank) = std::env::var("NMOI_SVS_BANK")
            .ok()
            .filter(|v| !v.is_empty())
        else {
            return;
        };
        OrtRunner::init(&library).expect("ONNX 运行时加载");
        let runner = OrtRunner::new();
        let track = crate::voice::Track {
            lang: crate::voice::Lang::En,
            bpm: 120,
            notes: vec![
                crate::voice::Note {
                    lyric: "la".into(),
                    midi: 60,
                    beats: 1.0,
                },
                crate::voice::Note {
                    lyric: "la".into(),
                    midi: 62,
                    beats: 1.0,
                },
            ],
        };
        let notes = crate::voice::phonemize(&track, 1000.0 * 512.0 / 44100.0).unwrap();
        let audio = render(
            &runner,
            &SvsRequest {
                bank_dir: std::path::PathBuf::from(bank),
                notes,
                steps: 20,
                depth: 1.0,
                seed: None,
            },
        )
        .expect("渲染");
        assert!(audio.wav.starts_with(b"RIFF"));
        assert_eq!(audio.sample_rate, 44_100);
        assert!(audio.duration_ms > 500, "{}", audio.duration_ms);
    }

    #[test]
    fn mel_base_scale_is_ln10_or_identity() {
        assert!((mel_base_scale("e", "10") - std::f32::consts::LOG10_E).abs() < 1e-6);
        assert!((mel_base_scale("10", "e") - std::f32::consts::LN_10).abs() < 1e-6);
        assert_eq!(mel_base_scale("10", "10"), 1.0);
    }
}
