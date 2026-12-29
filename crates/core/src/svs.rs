//! 唱歌引擎（DiffSinger）的**确定性那一半**（D636）。
//!
//! 唱歌那条链路分两截：歌词 → 音素 → 音符已经在 `voice.rs`（不依赖任何模型）；
//! 剩下的那一截是"音符 + 声库 → 音频"，要 ONNX 运行时。这一份把**不碰 ONNX 的部分**
//! 先钉下来：声库配置（`dsconfig.yaml`）、音素表（`phonemes.txt` / `phonemes.json`）、
//! 帧数 / 频率 / 重采样 / 采样参数的算法，以及 [`SvsEngine`] 这个口子。
//!
//! # 为什么先做这一半
//!
//! ONNX 运行时还没接（`notes/voice.md` §3.7 的「还没接的」）——它要么引一个新 crate
//! （`Cargo.lock` 得动，本机不跑 cargo，见 D498），要么走 Kotlin 那边的 onnxruntime AAR
//! 再经 JNI 回调。两条路都还没定，但**这一半两条路都要用**，而且能在这里跑单测。
//!
//! # 算法从哪来
//!
//! 口径照 `erz0r/warble`（MIT）与它移植的 OpenUtau（MIT）：帧数累计取整、头尾各 8 帧 SP、
//! 采样参数按图里有没有 `steps` / `depth` / `speedup` 决定。抄口径不抄代码——
//! 数字对不上时，症状是"唱出来短了半拍"，很难查。

use std::collections::HashMap;

/// 头尾各补几帧 SP（与 OpenUtau 的 `DiffSingerRenderer` 同一个数）。
pub const HEAD_FRAMES: usize = 8;
pub const TAIL_FRAMES: usize = 8;

/// 一段要送进声学模型的音素：`(音素, 帧数, 音符下标)`。`-1` = 补的 SP。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Segment {
    pub phoneme: String,
    pub frames: usize,
    pub note: i32,
}

/// 声库的 `dsconfig.yaml`（只读我们要用的那些键，默认值照 OpenUtau 的 `DiffSingerConfig`）。
#[derive(Debug, Clone, PartialEq)]
pub struct DsConfig {
    /// 声学模型相对路径（`dsconfig.yaml` 所在目录为基准）。
    pub acoustic: Option<String>,
    pub vocoder: Option<String>,
    /// 语言模型（`linguistic.onnx`）的相对路径。顶层 `dsconfig.yaml` 一般没有这一项，
    /// 它写在 `dsvariance/dsconfig.yaml` 里（相对那个子目录）。
    pub linguistic: Option<String>,
    pub phonemes: String,
    pub languages: Option<String>,
    pub speakers: Vec<String>,
    pub hidden_size: usize,
    pub use_key_shift_embed: bool,
    pub use_speed_embed: bool,
    pub use_energy_embed: bool,
    pub use_breathiness_embed: bool,
    pub use_voicing_embed: bool,
    pub use_tension_embed: bool,
    pub use_continuous_acceleration: bool,
    pub use_lang_id: bool,
    pub use_variable_depth: bool,
    pub max_depth: f64,
    pub sample_rate: u32,
    pub hop_size: u32,
    pub win_size: u32,
    pub fft_size: u32,
    pub num_mel_bins: u32,
    pub mel_fmin: f64,
    pub mel_fmax: f64,
    pub mel_base: String,
    pub mel_scale: String,
    /// `augmentation_args.random_pitch_shifting.range`：性别那一维的满刻度。
    pub key_shift_range: Option<(f64, f64)>,
    pub predict_dur: bool,
    pub predict_energy: bool,
    pub predict_breathiness: bool,
    pub predict_voicing: bool,
    pub predict_tension: bool,
}

impl Default for DsConfig {
    fn default() -> Self {
        Self {
            acoustic: None,
            vocoder: None,
            linguistic: None,
            phonemes: "phonemes.txt".to_string(),
            languages: None,
            speakers: Vec::new(),
            hidden_size: 256,
            use_key_shift_embed: false,
            use_speed_embed: false,
            use_energy_embed: false,
            use_breathiness_embed: false,
            use_voicing_embed: false,
            use_tension_embed: false,
            use_continuous_acceleration: false,
            use_lang_id: false,
            use_variable_depth: false,
            max_depth: 0.0,
            sample_rate: 44_100,
            hop_size: 512,
            win_size: 2048,
            fft_size: 2048,
            num_mel_bins: 128,
            mel_fmin: 40.0,
            mel_fmax: 16_000.0,
            mel_base: "10".to_string(),
            mel_scale: "slaney".to_string(),
            key_shift_range: None,
            predict_dur: true,
            predict_energy: true,
            predict_breathiness: true,
            predict_voicing: false,
            predict_tension: false,
        }
    }
}

impl DsConfig {
    /// 一帧多少毫秒（`1000 * hop / sample_rate`）。声学与声码器各有一份，按各自配置算。
    pub fn frame_ms(&self) -> f64 {
        1000.0 * self.hop_size as f64 / self.sample_rate.max(1) as f64
    }
}

/// 音素表：音素名 → token id。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PhonemeTable {
    ids: HashMap<String, u32>,
    names: Vec<String>,
}

impl PhonemeTable {
    /// `phonemes.txt`：一行一个音素，行号就是 id；**重复的以后出现的为准**（OpenUtau 的字典赋值口径）。
    pub fn from_txt(text: &str) -> Self {
        let mut ids = HashMap::new();
        let mut names = Vec::new();
        for (index, line) in text.lines().enumerate() {
            let name = line.trim_end_matches('\r');
            if name.is_empty() {
                names.push(String::new());
                continue;
            }
            ids.insert(name.to_string(), index as u32);
            names.push(name.to_string());
        }
        Self { ids, names }
    }

    /// `phonemes.json`：`{音素: id}`。
    pub fn from_json(text: &str) -> Result<Self, String> {
        let map: HashMap<String, u32> = serde_json::from_str(text)
            .map_err(|error| format!("phonemes.json 读不出来：{error}"))?;
        let mut names = vec![String::new(); map.values().copied().max().unwrap_or(0) as usize + 1];
        for (name, id) in &map {
            names[*id as usize] = name.clone();
        }
        Ok(Self { ids: map, names })
    }

    pub fn id(&self, phoneme: &str) -> Option<u32> {
        self.ids.get(phoneme).copied()
    }

    pub fn name(&self, id: u32) -> Option<&str> {
        self.names.get(id as usize).map(|text| text.as_str())
    }

    pub fn len(&self) -> usize {
        self.names.len()
    }

    pub fn is_empty(&self) -> bool {
        self.names.is_empty()
    }
}

/// 一次唱歌渲染的请求。
#[derive(Debug, Clone, PartialEq)]
pub struct SvsRequest {
    /// 声库根目录（里面有 `dsconfig.yaml`）。
    pub bank_dir: std::path::PathBuf,
    /// 音符（`voice::phonemize` 的输出）。
    pub notes: Vec<crate::voice::SungNote>,
    /// 声学模型的采样步数（OpenUtau 默认 20）。
    pub steps: u32,
    /// 深度（`use_variable_depth` 开了才有意义，0–`max_depth`）。
    pub depth: f64,
    /// 随机种子（噪声）；`None` = 由引擎自己取。
    pub seed: Option<u64>,
}

/// 渲染出来的音频：16-bit PCM 单声道 wav 的字节 + 时长。
#[derive(Debug, Clone, PartialEq)]
pub struct SvsAudio {
    pub wav: Vec<u8>,
    pub sample_rate: u32,
    pub duration_ms: u64,
}

#[derive(Debug, thiserror::Error)]
pub enum SvsError {
    /// 这一版没有唱歌引擎运行时（默认就是这一条）。
    #[error("唱歌引擎运行时还没接：这一版不带 ONNX 运行时")]
    NotAvailable,
    #[error("声库读不出来：{0}")]
    Bank(String),
    #[error("模型不在：{0}")]
    ModelMissing(String),
    #[error("音素不在模型的词表里：{0}")]
    Phoneme(String),
    #[error("引擎报错：{0}")]
    Backend(String),
}

/// 唱歌引擎（DiffSinger）。实现放平台侧（ONNX 运行时）。
///
/// `render` 是**阻塞**的：调用方自己在 IO 线程上调。
pub trait SvsEngine: Send + Sync {
    fn name(&self) -> &str;
    fn render(&self, request: &SvsRequest) -> Result<SvsAudio, SvsError>;
}

// ------------------------------------------------------------ 确定性的那几个算法

/// 毫秒时长 → 帧数（累计取整，四舍六入五成双；`+0.5` 让每个边界落在包含它的那一帧）。
///
/// 逐个取整会让误差累积：40 个 12.5 ms 的音符，逐个取整每次差半帧，最后差出 20 帧。
pub fn durations_ms_to_frames(durations_ms: &[f64], frame_ms: f64) -> Result<Vec<usize>, String> {
    if frame_ms <= 0.0 {
        return Err("frame_ms 要大于 0".into());
    }
    let mut out = Vec::with_capacity(durations_ms.len());
    let mut acc = 0.0_f64;
    let mut prev = 0_i64;
    for duration in durations_ms {
        if *duration < 0.0 {
            return Err(format!("负的时长：{duration}"));
        }
        acc += duration;
        let frame = round_half_even(acc / frame_ms + 0.5);
        out.push((frame - prev).max(0) as usize);
        prev = frame;
    }
    Ok(out)
}

/// 四舍六入五成双（C# 的 `Math.Round(x, MidpointRounding.ToEven)`）。
pub(crate) fn round_half_even(value: f64) -> i64 {
    let floor = value.floor();
    let diff = value - floor;
    let base = floor as i64;
    if diff > 0.5 || (diff == 0.5 && base % 2 != 0) {
        base + 1
    } else {
        base
    }
}

/// 音符 → 送进声学模型的音素段：头尾各补 [`HEAD_FRAMES`] / [`TAIL_FRAMES`] 帧 SP，
/// 音符之间有空隙也补 SP。
///
/// 每个音符的帧数按音素**均分**（最后一个拿余数）——声库带 `dsdur` 时由
/// `svs_onnx::render` 用模型预测的时长按音符缩放覆盖。
pub fn padded_segments(notes: &[crate::voice::SungNote]) -> Vec<Segment> {
    let mut out = Vec::new();
    out.push(Segment {
        phoneme: "SP".to_string(),
        frames: HEAD_FRAMES,
        note: -1,
    });
    for (index, note) in notes.iter().enumerate() {
        let phonemes = note.phonemes.as_slice();
        if phonemes.is_empty() {
            continue;
        }
        let each = note.frames / phonemes.len();
        let mut remainder = note.frames % phonemes.len();
        for phoneme in phonemes.iter() {
            let mut frames = each;
            if remainder > 0 {
                frames += 1;
                remainder -= 1;
            }
            out.push(Segment {
                phoneme: phoneme.clone(),
                frames,
                note: index as i32,
            });
        }
    }
    out.push(Segment {
        phoneme: "SP".to_string(),
        frames: TAIL_FRAMES,
        note: -1,
    });
    out
}

/// MIDI 音高 → 频率（Hz）。A4 = 69 = 440 Hz。
pub fn tone_to_freq(tone: f64) -> f64 {
    440.0 * 2.0_f64.powf((tone - 69.0) / 12.0)
}

/// 采样参数：按图里**实际有**的输入名决定发 `steps` / `depth` / `speedup` 哪几个。
///
/// 连续加速（`use_continuous_acceleration`）与离散深度是两套写法，混着发模型会报形状错。
pub fn sampling_feeds(
    continuous_acceleration: bool,
    steps: u32,
    depth: f64,
    has_steps: bool,
    has_depth: bool,
) -> Vec<(&'static str, f64)> {
    let mut out = Vec::new();
    if continuous_acceleration || has_steps {
        if has_depth {
            out.push(("depth", depth));
        }
        out.push(("steps", steps as f64));
    } else if has_depth {
        let d = (depth * 1000.0).round() as i64;
        let speedup = (d / steps.max(1) as i64).max(1);
        let d = d / speedup * speedup;
        out.push(("depth", d as f64));
    } else {
        let speedup = speedup_for_steps(steps);
        out.push(("speedup", speedup as f64));
    }
    out
}

/// 不超过 `1000 / steps` 的、能整除 1000 的最大因子（OpenUtau 的 `speedup`）。
pub fn speedup_for_steps(steps: u32) -> u32 {
    let mut speedup = (1000 / steps.max(1)).max(1);
    while 1000 % speedup != 0 && speedup > 1 {
        speedup -= 1;
    }
    speedup
}

/// 线性重采样（`length` 个点）。帧长不同时按时间轴对齐。
pub fn resample_curve(curve: &[f32], length: usize, src_ms: f64, dst_ms: f64) -> Vec<f32> {
    if curve.is_empty() || length == 0 {
        return Vec::new();
    }
    if length == curve.len() && (src_ms - dst_ms).abs() < 1e-3 {
        return curve.to_vec();
    }
    if length == 1 {
        return vec![curve[0]];
    }
    let mut out = Vec::with_capacity(length);
    for index in 0..length {
        let x = if curve.len() > 1 {
            index as f64 * dst_ms / src_ms
        } else {
            0.0
        };
        let clamped = x.clamp(0.0, (curve.len() - 1) as f64);
        let lo = clamped.floor() as usize;
        let hi = (lo + 1).min(curve.len() - 1);
        let t = (clamped - lo as f64) as f32;
        out.push(curve[lo] * (1.0 - t) + curve[hi] * t);
    }
    out
}

// ------------------------------------------------------------ dsconfig.yaml（只认我们要的键）

/// 一个极小的 YAML 子集：`key: value`、缩进嵌套、`- item` 列表、`[a, b]` 内联列表。
///
/// 只给 `dsconfig.yaml` 用。不引 YAML 库：多一个依赖换来的是一整套我们永远用不到的东西，
/// 而这份文件的形状是固定的（OpenUtau 导出的那几种写法）。
#[derive(Debug, Clone, PartialEq)]
enum Yaml {
    Scalar(String),
    List(Vec<Yaml>),
    Map(Vec<(String, Yaml)>),
}

impl Yaml {
    fn get(&self, key: &str) -> Option<&Yaml> {
        match self {
            Yaml::Map(rows) => rows
                .iter()
                .find(|(name, _)| name.eq_ignore_ascii_case(key))
                .map(|(_, value)| value),
            _ => None,
        }
    }

    fn scalar(&self) -> Option<&str> {
        match self {
            Yaml::Scalar(text) => Some(text.as_str()),
            _ => None,
        }
    }

    fn list(&self) -> Option<&[Yaml]> {
        match self {
            Yaml::List(items) => Some(items.as_slice()),
            _ => None,
        }
    }
}

fn parse_yaml(text: &str) -> Yaml {
    let lines: Vec<(usize, String)> = text
        .lines()
        .map(|line| {
            let trimmed = line.trim_end();
            let indent = trimmed.len() - trimmed.trim_start().len();
            (indent, trimmed.trim_start().to_string())
        })
        .filter(|(_, content)| !content.is_empty() && !content.starts_with('#'))
        .collect();
    let mut index = 0;
    parse_block(
        &lines,
        &mut index,
        lines.first().map(|(indent, _)| *indent).unwrap_or(0),
    )
}

fn parse_block(lines: &[(usize, String)], index: &mut usize, indent: usize) -> Yaml {
    if *index >= lines.len() {
        return Yaml::Map(Vec::new());
    }
    if lines[*index].1.starts_with("- ") || lines[*index].1 == "-" {
        let mut items = Vec::new();
        while *index < lines.len() && lines[*index].0 == indent && lines[*index].1.starts_with('-')
        {
            let content = lines[*index].1.trim_start_matches('-').trim().to_string();
            *index += 1;
            if content.is_empty() {
                // 列表项下面还能有缩进块（`- key: value` 那种），这里用不到，跳过。
                while *index < lines.len() && lines[*index].0 > indent {
                    *index += 1;
                }
                items.push(Yaml::Map(Vec::new()));
            } else {
                items.push(Yaml::Scalar(unquote(&content)));
            }
        }
        return Yaml::List(items);
    }
    let mut rows = Vec::new();
    while *index < lines.len() {
        let (line_indent, content) = &lines[*index];
        if *line_indent < indent || content.starts_with('-') {
            break;
        }
        if *line_indent > indent {
            // 上一行没有 key 就直接缩进：认不出，跳过这一行。
            *index += 1;
            continue;
        }
        let Some((key, rest)) = content.split_once(':') else {
            *index += 1;
            continue;
        };
        let key = key.trim().to_string();
        let rest = rest.trim();
        *index += 1;
        let value = if rest.is_empty() {
            // 值在下面：可能更深缩进，也可能是同缩进的 `- item` 列表。
            let nested = match lines.get(*index) {
                Some((next_indent, _)) if *next_indent > indent => Some(*next_indent),
                Some((next_indent, next)) if *next_indent == indent && next.starts_with('-') => {
                    Some(indent)
                }
                _ => None,
            };
            match nested {
                Some(inner) => parse_block(lines, index, inner),
                None => Yaml::Scalar(String::new()),
            }
        } else if rest.starts_with('[') && rest.ends_with(']') {
            let inner = &rest[1..rest.len() - 1];
            Yaml::List(
                inner
                    .split(',')
                    .map(|item| Yaml::Scalar(unquote(item.trim())))
                    .collect(),
            )
        } else {
            Yaml::Scalar(unquote(rest))
        };
        rows.push((key, value));
    }
    Yaml::Map(rows)
}

fn unquote(text: &str) -> String {
    let trimmed = text.trim();
    if trimmed.len() >= 2
        && ((trimmed.starts_with('"') && trimmed.ends_with('"'))
            || (trimmed.starts_with('\'') && trimmed.ends_with('\'')))
    {
        trimmed[1..trimmed.len() - 1].to_string()
    } else {
        trimmed.to_string()
    }
}

fn yaml_bool(value: Option<&Yaml>, default: bool) -> bool {
    match value.and_then(Yaml::scalar) {
        Some("true") | Some("True") | Some("yes") => true,
        Some("false") | Some("False") | Some("no") => false,
        _ => default,
    }
}

fn yaml_f64(value: Option<&Yaml>, default: f64) -> f64 {
    value
        .and_then(Yaml::scalar)
        .and_then(|text| text.parse().ok())
        .unwrap_or(default)
}

fn yaml_u32(value: Option<&Yaml>, default: u32) -> u32 {
    value
        .and_then(Yaml::scalar)
        .and_then(|text| text.parse().ok())
        .unwrap_or(default)
}

/// 读一份 `dsconfig.yaml`。认不出的键忽略（声库里有一堆训练时的参数，我们不看）。
pub fn parse_dsconfig(text: &str) -> DsConfig {
    let root = parse_yaml(text);
    let mut config = DsConfig::default();
    let text_of = |key: &str| -> Option<String> {
        root.get(key)
            .and_then(Yaml::scalar)
            .map(str::to_string)
            .filter(|value| !value.is_empty() && value != "null")
    };
    config.acoustic = text_of("acoustic");
    config.vocoder = text_of("vocoder");
    config.linguistic = text_of("linguistic");
    if let Some(path) = text_of("phonemes") {
        config.phonemes = path;
    }
    config.languages = text_of("languages");
    if let Some(items) = root.get("speakers").and_then(Yaml::list) {
        config.speakers = items
            .iter()
            .filter_map(Yaml::scalar)
            .filter(|name| !name.is_empty() && *name != "null")
            .map(str::to_string)
            .collect();
    }
    config.hidden_size = yaml_u32(root.get("hidden_size"), config.hidden_size as u32) as usize;
    config.use_key_shift_embed = yaml_bool(root.get("use_key_shift_embed"), false);
    config.use_speed_embed = yaml_bool(root.get("use_speed_embed"), false);
    config.use_energy_embed = yaml_bool(root.get("use_energy_embed"), false);
    config.use_breathiness_embed = yaml_bool(root.get("use_breathiness_embed"), false);
    config.use_voicing_embed = yaml_bool(root.get("use_voicing_embed"), false);
    config.use_tension_embed = yaml_bool(root.get("use_tension_embed"), false);
    config.use_continuous_acceleration = yaml_bool(root.get("use_continuous_acceleration"), false);
    config.use_lang_id = yaml_bool(root.get("use_lang_id"), false);
    config.use_variable_depth = {
        let explicit = root.get("use_variable_depth");
        if explicit.is_some() {
            yaml_bool(explicit, false)
        } else {
            yaml_bool(root.get("use_shallow_diffusion"), false)
        }
    };
    config.max_depth = yaml_f64(root.get("max_depth"), 0.0);
    config.sample_rate = yaml_u32(root.get("sample_rate"), config.sample_rate);
    config.hop_size = yaml_u32(root.get("hop_size"), config.hop_size);
    config.win_size = yaml_u32(root.get("win_size"), config.win_size);
    config.fft_size = yaml_u32(root.get("fft_size"), config.fft_size);
    config.num_mel_bins = yaml_u32(root.get("num_mel_bins"), config.num_mel_bins);
    config.mel_fmin = yaml_f64(root.get("mel_fmin"), config.mel_fmin);
    config.mel_fmax = yaml_f64(root.get("mel_fmax"), config.mel_fmax);
    if let Some(base) = text_of("mel_base") {
        config.mel_base = base;
    }
    if let Some(scale) = text_of("mel_scale") {
        config.mel_scale = scale;
    }
    config.predict_dur = yaml_bool(root.get("predict_dur"), true);
    config.predict_energy = yaml_bool(root.get("predict_energy"), true);
    config.predict_breathiness = yaml_bool(root.get("predict_breathiness"), true);
    config.predict_voicing = yaml_bool(root.get("predict_voicing"), false);
    config.predict_tension = yaml_bool(root.get("predict_tension"), false);
    if let Some(range) = root
        .get("augmentation_args")
        .and_then(|args| args.get("random_pitch_shifting"))
        .and_then(|shift| shift.get("range"))
        .and_then(Yaml::list)
    {
        let numbers: Vec<f64> = range
            .iter()
            .filter_map(Yaml::scalar)
            .filter_map(|text| text.parse().ok())
            .collect();
        if numbers.len() == 2 {
            config.key_shift_range = Some((numbers[0], numbers[1]));
        }
    }
    config
}

#[cfg(test)]
mod tests {
    use super::*;

    const DSCONFIG: &str = r#"
acoustic: dsmain/acoustic.onnx
augmentation_args:
  fixed_pitch_shifting:
    enabled: false
    scale: 0.5
    targets:
    - -5.0
    - 5.0
  random_pitch_shifting:
    enabled: true
    range:
    - -5.0
    - 5.0
    scale: 0.75
  random_time_stretching:
    enabled: true
    range:
    - 0.5
    - 2.0
    scale: 0.75
fft_size: 2048
fmax: null
fmin: null
hop_size: 512
max_depth: 0.4
mel_base: e
mel_scale: slaney
num_mel_bins: 128
phonemes: dsmain/phonemes.txt
sample_rate: 44100
singer_type: diffsinger
speakers:
- dsmain/embeds/acoustic/EcklTiger_Acoustic_acoustic.data
use_breathiness_embed: false
use_continuous_acceleration: true
use_energy_embed: false
use_key_shift_embed: true
use_speed_embed: true
use_tension_embed: true
use_variable_depth: true
use_voicing_embed: false
vocoder: dsvocoder/nsf_hifigan_44.1k_hop512_128bin_2024.02
win_size: 2048
"#;

    #[test]
    fn reads_the_keys_we_use() {
        let config = parse_dsconfig(DSCONFIG);
        assert_eq!(config.acoustic.as_deref(), Some("dsmain/acoustic.onnx"));
        assert_eq!(config.phonemes, "dsmain/phonemes.txt");
        assert_eq!(config.speakers.len(), 1);
        assert_eq!(config.sample_rate, 44_100);
        assert_eq!(config.hop_size, 512);
        assert_eq!(config.num_mel_bins, 128);
        assert_eq!(config.mel_base, "e");
        assert_eq!(config.mel_scale, "slaney");
        assert!(config.use_key_shift_embed);
        assert!(config.use_variable_depth);
        assert!(config.use_continuous_acceleration);
        assert!(!config.use_voicing_embed);
        assert_eq!(config.max_depth, 0.4);
        assert_eq!(config.key_shift_range, Some((-5.0, 5.0)));
        // 44100 / 512 → 一帧 11.61 ms
        assert!((config.frame_ms() - 11.609_977).abs() < 1e-3);
        // 文件里没写的键用默认值
        assert!(config.predict_dur);
        assert!(!config.predict_voicing);
    }

    #[test]
    fn defaults_fill_in_when_the_file_is_bare() {
        let config = parse_dsconfig("acoustic: a.onnx\n");
        assert_eq!(config.phonemes, "phonemes.txt");
        assert_eq!(config.sample_rate, 44_100);
        assert_eq!(config.hidden_size, 256);
        assert_eq!(config.key_shift_range, None);
    }

    #[test]
    fn phoneme_table_is_line_index() {
        let table = PhonemeTable::from_txt("SP\na\ni\n");
        assert_eq!(table.id("SP"), Some(0));
        assert_eq!(table.id("a"), Some(1));
        assert_eq!(table.id("i"), Some(2));
        assert_eq!(table.name(1), Some("a"));
        assert_eq!(table.id("zz"), None);
    }

    #[test]
    fn phoneme_json_is_name_to_id() {
        let table = PhonemeTable::from_json(r#"{"SP":0,"a":1,"i":2}"#).unwrap();
        assert_eq!(table.id("i"), Some(2));
        assert_eq!(table.name(2), Some("i"));
    }

    #[test]
    fn durations_round_cumulatively_half_to_even() {
        // 累计取整：6 ms 一段、10 ms 一帧 → 1、1、0（逐段取整会得到 1、1、1，多出两帧）
        assert_eq!(
            durations_ms_to_frames(&[6.0, 6.0, 6.0], 10.0).unwrap(),
            vec![1, 1, 0]
        );
        // 正好落在半帧上 → 取偶（2.5 → 2，3.5 → 4）
        assert_eq!(durations_ms_to_frames(&[20.0], 10.0).unwrap(), vec![2]);
        assert_eq!(durations_ms_to_frames(&[30.0], 10.0).unwrap(), vec![4]);
        assert!(durations_ms_to_frames(&[-1.0], 10.0).is_err());
    }

    #[test]
    fn padded_segments_bracket_with_sp() {
        let notes = vec![
            crate::voice::SungNote {
                lyric: "一".into(),
                midi: 60,
                frames: 10,
                phonemes: vec!["y".into(), "i".into()],
            },
            crate::voice::SungNote {
                lyric: "闪".into(),
                midi: 62,
                frames: 9,
                phonemes: vec!["sh".into(), "an".into()],
            },
        ];
        let segments = padded_segments(&notes);
        assert_eq!(segments.first().unwrap().phoneme, "SP");
        assert_eq!(segments.first().unwrap().frames, HEAD_FRAMES);
        assert_eq!(segments.last().unwrap().phoneme, "SP");
        assert_eq!(segments.last().unwrap().frames, TAIL_FRAMES);
        let body: Vec<_> = segments[1..segments.len() - 1].to_vec();
        assert_eq!(body.len(), 4);
        assert_eq!(body[0].phoneme, "y");
        assert_eq!(body[0].note, 0);
        assert_eq!(body[0].frames + body[1].frames, 10);
        assert_eq!(body[2].phoneme, "sh");
        assert_eq!(body[2].note, 1);
        assert_eq!(body[2].frames + body[3].frames, 9);
    }

    #[test]
    fn tone_to_freq_matches_a4() {
        assert!((tone_to_freq(69.0) - 440.0).abs() < 1e-6);
        assert!((tone_to_freq(81.0) - 880.0).abs() < 1e-3);
        assert!((tone_to_freq(60.0) - 261.6256).abs() < 1e-2);
    }

    #[test]
    fn sampling_feeds_follow_the_graph() {
        // 连续加速 + 图里有 steps/depth
        let feeds = sampling_feeds(true, 20, 0.4, true, true);
        assert!(feeds
            .iter()
            .any(|(name, value)| *name == "steps" && *value == 20.0));
        assert!(feeds
            .iter()
            .any(|(name, value)| *name == "depth" && (*value - 0.4).abs() < 1e-9));
        // 离散深度：depth 是整数毫秒，speedup 整除
        let feeds = sampling_feeds(false, 20, 0.4, false, true);
        assert!(feeds.iter().any(|(name, _)| *name == "depth"));
        // 都没有就发 speedup
        let feeds = sampling_feeds(false, 20, 1.0, false, false);
        assert_eq!(feeds, vec![("speedup", 50.0)]);
        assert_eq!(speedup_for_steps(20), 50);
    }

    #[test]
    fn resample_curve_keeps_length_and_endpoints() {
        let curve = vec![0.0_f32, 1.0, 2.0];
        let out = resample_curve(&curve, 5, 10.0, 10.0);
        assert_eq!(out.len(), 5);
        assert!((out[0] - 0.0).abs() < 1e-6);
        assert!((out[4] - 2.0).abs() < 1e-6);
        // 长度相同、帧长相同 → 原样
        assert_eq!(resample_curve(&curve, 3, 10.0, 10.0), curve);
    }
}
