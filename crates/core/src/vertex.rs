//! Vertex AI 的服务账号鉴权（D646）。
//!
//! 用户 2026-12-29 定的第二步：服务账号 JSON → RS256 JWT → 换 access token。
//! 第一步（手填 Access Token）已经在 D644 里能用；这一层是让「把服务账号 JSON 当 KEY 填进去」
//! 也能直接跑——不用每小时手贴一次 token。
//!
//! 三条约束：
//!
//! - **不引新 crate**：`ring` 本来就在依赖树里（rustls 用它的 RSA/ECDSA），
//!   这里只借它的 `RsaKeyPair` 签 RS256；
//! - **token 缓存到过期前 60 秒**：每发一轮都换一次 token 等于每轮多一次网络往返，
//!   而 Google 的 token 有效期是一小时；
//! - **不打印私钥**：报错只说缺哪个字段 / 哪一步失败，绝不把 JSON 原文带进消息。
//!
//! 入口只有 [`access_token`]：给一段服务账号 JSON 与当前时间，返回可用的 access token。

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use serde_json::Value;

use crate::transport::{HttpRequest, Transport};

/// Cloud Platform 的完整权限范围（Vertex AI 的调用都在它下面）。
pub const SCOPE: &str = "https://www.googleapis.com/auth/cloud-platform";
/// 服务账号 JSON 里没写 `token_uri` 时的默认值。
pub const DEFAULT_TOKEN_URI: &str = "https://oauth2.googleapis.com/token";

/// 服务账号 JSON 里这一层要用的三个字段。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServiceAccount {
    pub client_email: String,
    pub private_key: String,
    pub token_uri: String,
}

/// 解析服务账号 JSON。缺哪个字段就点哪个名。
pub fn parse(json: &str) -> Result<ServiceAccount, String> {
    let value: Value = serde_json::from_str(json)
        .map_err(|error| format!("服务账号 JSON 不是合法 JSON：{error}"))?;
    let object = value
        .as_object()
        .ok_or_else(|| "服务账号 JSON 必须是一个对象".to_string())?;
    let client_email = object
        .get("client_email")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .ok_or_else(|| "服务账号 JSON 缺 client_email".to_string())?
        .to_string();
    let private_key = object
        .get("private_key")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .ok_or_else(|| "服务账号 JSON 缺 private_key".to_string())?
        .to_string();
    let token_uri = object
        .get("token_uri")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .unwrap_or(DEFAULT_TOKEN_URI)
        .to_string();
    Ok(ServiceAccount {
        client_email,
        private_key,
        token_uri,
    })
}

/// base64url（不带 `=` 填充）——JWT 用的那一套。
fn b64url(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 63) as usize] as char);
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 63) as usize] as char);
        }
    }
    out
}

/// PEM（`-----BEGIN PRIVATE KEY-----`）→ DER。ring 的 `from_pkcs8` 只吃 DER。
fn pkcs8_der(pem: &str) -> Result<Vec<u8>, String> {
    let text = pem.trim();
    if !text.starts_with("-----BEGIN") {
        return Ok(text.as_bytes().to_vec());
    }
    let body: String = text
        .lines()
        .filter(|line| !line.starts_with("-----"))
        .map(str::trim)
        .collect();
    crate::base64::decode(&body).ok_or_else(|| "private_key 的 base64 解不开".to_string())
}

/// 签一个 RS256 JWT：`iss` 是服务账号邮箱、`aud` 是换 token 的地址、`scope` 是权限范围。
pub fn build_jwt(
    account: &ServiceAccount,
    scope: &str,
    now: i64,
    ttl: i64,
) -> Result<String, String> {
    let header = serde_json::json!({"alg": "RS256", "typ": "JWT"});
    let claims = serde_json::json!({
        "iss": account.client_email,
        "scope": scope,
        "aud": account.token_uri,
        "iat": now,
        "exp": now + ttl,
    });
    let signing_input = format!(
        "{}.{}",
        b64url(header.to_string().as_bytes()),
        b64url(claims.to_string().as_bytes())
    );
    let der = pkcs8_der(&account.private_key)?;
    let key = ring::signature::RsaKeyPair::from_pkcs8(&der)
        .map_err(|error| format!("服务账号的 private_key 读不出来（要 PKCS#8 PEM）：{error}"))?;
    let mut signature = vec![0u8; key.public().modulus_len()];
    key.sign(
        &ring::signature::RSA_PKCS1_SHA256,
        &ring::rand::SystemRandom::new(),
        signing_input.as_bytes(),
        &mut signature,
    )
    .map_err(|error| format!("JWT 签名失败：{error}"))?;
    Ok(format!("{signing_input}.{}", b64url(&signature)))
}

/// 用 JWT 换 access token。返回 `(token, 有效期秒数)`。
pub fn exchange_token<T: Transport + ?Sized>(
    transport: &T,
    account: &ServiceAccount,
    jwt: &str,
) -> Result<(String, i64), String> {
    let body =
        format!("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion={jwt}");
    let mut request = HttpRequest::post(account.token_uri.clone())
        .header("content-type", "application/x-www-form-urlencoded")
        .header("accept", "application/json");
    request.body = body.into_bytes();
    let mut response = transport
        .execute(request)
        .map_err(|error| format!("换 token 失败：{error}"))?;
    let status = response.status;
    let text = response
        .read_to_string()
        .map_err(|error| format!("读 token 响应失败：{error}"))?;
    if !(200..300).contains(&status) {
        let snippet: String = text.chars().take(300).collect();
        return Err(format!("换 token 被拒（HTTP {status}）：{snippet}"));
    }
    let value: Value =
        serde_json::from_str(&text).map_err(|error| format!("token 响应不是 JSON：{error}"))?;
    let token = value
        .get("access_token")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|token| !token.is_empty())
        .ok_or_else(|| "token 响应里没有 access_token".to_string())?
        .to_string();
    let expires_in = value
        .get("expires_in")
        .and_then(Value::as_u64)
        .map(|value| value as i64)
        .unwrap_or(3600);
    Ok((token, expires_in))
}

type Cache = HashMap<String, (String, i64)>;

fn cache() -> &'static Mutex<Cache> {
    static CACHE: OnceLock<Mutex<Cache>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 拿一个能用的 access token（带缓存，过期前 60 秒就换新的）。
///
/// `json` 是用户填在 KEY 那一格里的服务账号 JSON 原文。
pub fn access_token<T: Transport + ?Sized>(
    transport: &T,
    json: &str,
    now: i64,
) -> Result<String, String> {
    let account = parse(json)?;
    let key = format!("{}|{}", account.client_email, account.token_uri);
    if let Ok(table) = cache().lock() {
        if let Some((token, expires_at)) = table.get(&key) {
            if *expires_at - 60 > now {
                return Ok(token.clone());
            }
        }
    }
    let jwt = build_jwt(&account, SCOPE, now, 3600)?;
    let (token, expires_in) = exchange_token(transport, &account, &jwt)?;
    if let Ok(mut table) = cache().lock() {
        table.insert(key, (token.clone(), now + expires_in));
    }
    Ok(token)
}

/// 这段 KEY 是不是服务账号 JSON（以 `{` 开头）。
pub fn looks_like_service_account(key: &str) -> bool {
    key.trim_start().starts_with('{')
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transport::{HttpResponse, TransportError};
    use std::io::Cursor;
    use std::sync::atomic::{AtomicUsize, Ordering};

    /// 一张丢弃用的测试密钥（不是任何真实账号的）。只在单测里签个 JWT。
    const TEST_KEY: &str = r#"-----BEGIN PRIVATE KEY-----
MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDhfw0ClOmdfGHf
L7rmknPByeARIzReOz7f0svcw4grCWpNydTciMzy55aF3ktgGL55KMObr2Usr8SD
i7/hfelT2xxpmTzivzkHO428N4qpTaR1qasra+CNXoPa1NPasris+nmCEWQEyTuq
dQIzINxsn1BSY0Nv33b7UvvZ8eHEfmXos8fdHqg91qPnj4e42Vt6UbLz6uIztced
fGUSvw7+iCsoRZgeF9IKOpbSDS/tf0c048chfShFlWAa/o8brpH7mptVCKHCbDYY
LLeaga6VW+zENvDcMp6ADCajqHDF/ALNUyIoX7di6F09k9KMh3OvHkK8avORnP1H
vyRs+AnrAgMBAAECggEARAWY7ZnxHOYr+fECftJX4/HbSyAlCHXzwf3rLEW5mk3l
SODk+r+zn2SX5fsIHs1oC9FtrFWM/h1peMsbz1A1peuXVw14LehEMjfXShsxE2BO
B4ZukZMhslN8D/OaksLN7bRDGibX1o/DlWhliPnVNFkcmDXEXod481h1i6mpEqYD
bhexsb3Fuamm5mhpu1n2r49OdDTciF2mr0SMlDsB+kasRYFlf6/jieeatJM9HoWS
S7jac69Ae8hdxTAXIZewfwD2ftmly8RfC4xq/X1kzlNKSGJnzHkoHP2qkkvmDJoF
ceoogPGBSO3BdYOQq5Tpl5DRCwtBU1Jt2wi9rr5vlQKBgQDy1mTaw5HNerTYjMo/
a9Xz83kmilY9s4sus7438BiUOIW1DEVNG/V4vq5Lodgs2x8akWbhqVbwF0B3DwO1
FQejVCwt1WVlYAVTcCYWIAOWYuTEj1SUcbudGAgNMK2wszod9pdUvlCj1qH/8l/I
8qjQ78nCE734qyFpcouYknt87wKBgQDtuAf0QvZaOPIe9D9YvIk9pGIaAx9GJ/Db
IvMYabbxHOdOYqFu7AZZgUXG9hdz7XEljt1BgWy+zQN8HfmDhc84/+UF+nJF3UTC
lQX7mZQmVBFHCv2xyQpLphxIA9zJqYSca8csQnq7vxmgUm9jUWXvAXgyHFClr9Vp
GCXN6gl6xQKBgAxDw8hAxGZqYiPlyHk3ixDNJTtLFVv8a3UqYtsUZ0llKWuheQaR
+O3mQ4tSW0a4snN3EIkpMljh88GPopJMw5v+LlUKSBq8pMg4C9RmPYgk6oT68Dyn
GeCvTAjOgpdAFhlZUP9YtV3xAzGYHjpZ9yjGU5xXvuqGSiO3Q1GrZE1FAoGATcsm
1zm+swHlwll+DYUNiJ2t+QNCjcvuV1hVo4yc8MTbsVw3pjwZS9sxQY4xWJ/AomDh
aVl4g+xFkq2ghPkaOnYLtewiz1g880yfe5nj0LM8QDqJkU/QTbdbk/mnnFscabAf
qw1Kavx732p6x07RA+lAM23uunoTZeQgIwXO+l0CgYEA6uknUcrtGF5U+qVnlbFJ
4MIcN6ahAB8Y2pVTbL9Qf64A7ZSwD0txS8MkrJa1y3UGVvOJoNe/MNyTILsDYbJ3
LR0zXHYeoys1KQjhAUY+BI5/D0fQWbqnIzWEcCz9aE1hfZ9D7mZNN1SFprHl0VeG
RT5zMSSQK/Qqa/27nKn8Sgk=
-----END PRIVATE KEY-----
"#;

    fn account_json() -> String {
        serde_json::json!({
            "client_email": "tester@example.iam.gserviceaccount.com",
            "private_key": TEST_KEY,
            "token_uri": "https://oauth2.googleapis.com/token",
        })
        .to_string()
    }

    struct MockTransport {
        status: u16,
        body: String,
        calls: AtomicUsize,
        last: Mutex<Option<HttpRequest>>,
    }

    impl MockTransport {
        fn new(status: u16, body: &str) -> Self {
            Self {
                status,
                body: body.to_string(),
                calls: AtomicUsize::new(0),
                last: Mutex::new(None),
            }
        }
    }

    impl Transport for MockTransport {
        fn execute(&self, request: HttpRequest) -> Result<HttpResponse, TransportError> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            *self.last.lock().unwrap() = Some(request);
            Ok(HttpResponse {
                status: self.status,
                headers: Vec::new(),
                body: Box::new(Cursor::new(self.body.clone().into_bytes())),
            })
        }
    }

    /// 缺字段要点名；`token_uri` 不给有默认值。
    #[test]
    fn parse_names_the_missing_field() {
        let account = parse(&account_json()).expect("该解析得过");
        assert_eq!(
            account.client_email,
            "tester@example.iam.gserviceaccount.com"
        );
        assert_eq!(account.token_uri, DEFAULT_TOKEN_URI);

        let no_email = serde_json::json!({"private_key": TEST_KEY}).to_string();
        assert!(parse(&no_email).unwrap_err().contains("client_email"));
        let no_key = serde_json::json!({"client_email": "a@b"}).to_string();
        assert!(parse(&no_key).unwrap_err().contains("private_key"));
        assert!(parse("不是 JSON").unwrap_err().contains("不是合法 JSON"));
    }

    /// JWT 的形状：三段、头是 RS256、声明里有 iss/scope/aud/iat/exp，签名 256 字节（RSA-2048）。
    #[test]
    fn jwt_has_the_expected_shape() {
        let account = parse(&account_json()).unwrap();
        let jwt = build_jwt(&account, SCOPE, 1_700_000_000, 3600).expect("该签得出来");
        let parts: Vec<&str> = jwt.split('.').collect();
        assert_eq!(parts.len(), 3);
        assert!(!parts[0].contains('='), "base64url 不带填充");
        let decode = |text: &str| -> Vec<u8> {
            // 把 base64url 补回标准 base64 再解
            let mut padded = text.replace('-', "+").replace('_', "/");
            while padded.len() % 4 != 0 {
                padded.push('=');
            }
            crate::base64::decode(&padded).expect("能解回来")
        };
        let header: Value = serde_json::from_slice(&decode(parts[0])).unwrap();
        assert_eq!(header["alg"], "RS256");
        assert_eq!(header["typ"], "JWT");
        let claims: Value = serde_json::from_slice(&decode(parts[1])).unwrap();
        assert_eq!(claims["iss"], "tester@example.iam.gserviceaccount.com");
        assert_eq!(claims["scope"], SCOPE);
        assert_eq!(claims["aud"], DEFAULT_TOKEN_URI);
        assert_eq!(claims["iat"], 1_700_000_000);
        assert_eq!(claims["exp"], 1_700_003_600);
        assert_eq!(decode(parts[2]).len(), 256, "RSA-2048 的 RS256 签名");
    }

    /// 换 token：发的是表单、回的是 `access_token` + `expires_in`；被拒时把 HTTP 状态与原文带上。
    #[test]
    fn exchange_posts_a_form_and_reads_the_token() {
        let account = parse(&account_json()).unwrap();
        let transport =
            MockTransport::new(200, r#"{"access_token":"ya29.test","expires_in":3599}"#);
        let (token, expires_in) = exchange_token(&transport, &account, "jwt.value.sig").unwrap();
        assert_eq!(token, "ya29.test");
        assert_eq!(expires_in, 3599);
        let seen = transport.last.lock().unwrap().clone().unwrap();
        assert_eq!(seen.method, crate::transport::Method::Post);
        assert_eq!(seen.url, "https://oauth2.googleapis.com/token");
        let body = String::from_utf8(seen.body.clone()).unwrap();
        assert!(body.contains("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer"));
        assert!(body.contains("assertion=jwt.value.sig"));
        assert!(seen
            .headers
            .iter()
            .any(|(name, value)| name == "content-type"
                && value == "application/x-www-form-urlencoded"));

        let refused = MockTransport::new(400, r#"{"error":"invalid_grant"}"#);
        let error = exchange_token(&refused, &account, "jwt.value.sig").unwrap_err();
        assert!(error.contains("HTTP 400"), "{error}");
        assert!(error.contains("invalid_grant"), "{error}");
    }

    /// 缓存：同一份服务账号第二次不再发请求；过了「过期前 60 秒」才换新的。
    #[test]
    fn token_is_cached_until_sixty_seconds_before_expiry() {
        let json = account_json();
        let transport =
            MockTransport::new(200, r#"{"access_token":"ya29.cached","expires_in":3600}"#);
        let first = access_token(&transport, &json, 1_000).unwrap();
        assert_eq!(first, "ya29.cached");
        assert_eq!(transport.calls.load(Ordering::SeqCst), 1);
        // 一小时之内：直接用缓存
        let second = access_token(&transport, &json, 1_000 + 3000).unwrap();
        assert_eq!(second, "ya29.cached");
        assert_eq!(transport.calls.load(Ordering::SeqCst), 1);
        // 过期前 60 秒：换新的
        let third = access_token(&transport, &json, 1_000 + 3600 - 30).unwrap();
        assert_eq!(third, "ya29.cached");
        assert_eq!(transport.calls.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn service_account_keys_are_recognised_by_their_shape() {
        assert!(looks_like_service_account("  {\"client_email\":\"a\"}"));
        assert!(!looks_like_service_account("ya29.token"));
        assert!(!looks_like_service_account(""));
    }
}
