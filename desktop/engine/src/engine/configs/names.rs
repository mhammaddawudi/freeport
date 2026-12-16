//! What the app's own configs are called: "Freeport 3" and the server's
//! country, never the label they came with, which often carries a channel's
//! advert or a stranger's name. The country is read from that label when it
//! says one; the window draws its flag.

use serde::Serialize;

use super::link::{decode_base64, Kind, ShareLink};

/// One config of the public pool as the window lists it: no link, so it
/// cannot be copied out.
#[derive(Debug, Clone, Serialize)]
pub struct Listed {
    pub name: String,
    /// Two-letter country, empty when the label names none.
    pub country: String,
    pub delay_ms: u64,
    pub kbps: u64,
    /// Names the config for a pick without giving its link away.
    pub id: String,
}

/// A stable short id for a config: FNV-1a of its key, in hex.
pub fn id_of(link: &ShareLink) -> String {
    let hash = link.key().bytes().fold(0xcbf2_9ce4_8422_2325u64, |hash, byte| (hash ^ u64::from(byte)).wrapping_mul(0x0100_0000_01b3));
    format!("{hash:016x}")
}

pub fn public_name(index: usize) -> String {
    format!("Freeport {}", index + 1)
}

/// A config's own name: its `#fragment` (or VMess `ps`), else its server.
pub fn label_of(link: &ShareLink) -> String {
    let fragment = link
        .raw
        .split_once('#')
        .map(|(_, tail)| percent_decode(tail))
        .filter(|name| !name.trim().is_empty());
    let vmess = (link.kind == Kind::Vmess)
        .then(|| {
            let body = link.raw.trim_start_matches("vmess://");
            let body = body.split('#').next().unwrap_or(body);
            decode_base64(body)
                .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok())
                .and_then(|json| json.get("ps").and_then(|v| v.as_str()).map(str::to_string))
        })
        .flatten();
    fragment
        .or(vmess)
        .map(|name| name.trim().chars().take(MAX_NAME).collect::<String>())
        .filter(|name| !name.is_empty())
        .unwrap_or_else(|| format!("{}:{}", link.host, link.port))
}

const MAX_NAME: usize = 60;

/// The country `label` names: a flag in it, a country's name, or a code.
pub fn country_of(label: &str) -> String {
    let chars: Vec<char> = label.chars().collect();
    for pair in chars.windows(2) {
        if let (Some(a), Some(b)) = (regional(pair[0]), regional(pair[1])) {
            return format!("{a}{b}");
        }
    }
    let lower = label.to_lowercase();
    let words: Vec<&str> = lower.split(|c: char| !c.is_ascii_alphabetic()).filter(|w| !w.is_empty()).collect();
    if let Some(code) = words.iter().find_map(|word| NAMES.iter().find(|(name, _)| name == word).map(|(_, code)| *code)) {
        return code.to_string();
    }
    words
        .iter()
        .find(|word| word.len() == 2 && CODES.contains(&word.to_uppercase().as_str()))
        .map(|word| word.to_uppercase())
        .unwrap_or_default()
}

fn regional(c: char) -> Option<char> {
    let point = c as u32;
    (0x1F1E6..=0x1F1FF).contains(&point).then(|| char::from_u32('A' as u32 + point - 0x1F1E6)).flatten()
}

/// A share link's fragment with its `%XX` escapes decoded; bad escapes stay as written.
pub fn percent_decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                match u8::from_str_radix(std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("zz"), 16) {
                    Ok(value) => {
                        out.push(value);
                        i += 3;
                        continue;
                    }
                    Err(_) => out.push(b'%'),
                }
            }
            other => out.push(other),
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

const NAMES: [(&str, &str); 50] = [
    ("germany", "DE"), ("deutschland", "DE"), ("netherlands", "NL"), ("holland", "NL"),
    ("france", "FR"), ("finland", "FI"), ("sweden", "SE"), ("england", "GB"), ("uk", "GB"),
    ("britain", "GB"), ("usa", "US"), ("america", "US"), ("canada", "CA"), ("turkey", "TR"),
    ("turkiye", "TR"), ("russia", "RU"), ("japan", "JP"), ("singapore", "SG"), ("poland", "PL"),
    ("austria", "AT"), ("switzerland", "CH"), ("italy", "IT"), ("spain", "ES"), ("romania", "RO"),
    ("hungary", "HU"), ("czech", "CZ"), ("latvia", "LV"), ("lithuania", "LT"), ("estonia", "EE"),
    ("armenia", "AM"), ("georgia", "GE"), ("uae", "AE"), ("emirates", "AE"), ("india", "IN"),
    ("hongkong", "HK"), ("korea", "KR"), ("australia", "AU"), ("brazil", "BR"), ("norway", "NO"),
    ("denmark", "DK"), ("ireland", "IE"), ("belgium", "BE"), ("bulgaria", "BG"), ("ukraine", "UA"),
    ("kazakhstan", "KZ"), ("israel", "IL"), ("cyprus", "CY"), ("moldova", "MD"), ("serbia", "RS"),
    ("iran", "IR"),
];

const CODES: [&str; 38] = [
    "DE", "NL", "FR", "FI", "SE", "GB", "US", "CA", "TR", "RU", "JP", "SG", "PL", "AT", "CH",
    "IT", "ES", "RO", "HU", "CZ", "LV", "LT", "EE", "AM", "AE", "HK", "KR", "AU", "NO", "DK",
    "IE", "BE", "BG", "UA", "KZ", "CY", "MD", "RS",
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn countries_come_from_flags_names_or_codes() {
        assert_eq!(country_of("🇩🇪 Fast server"), "DE");
        assert_eq!(country_of("@channel | Netherlands 2"), "NL");
        assert_eq!(country_of("srv-fi-01"), "FI");
        assert_eq!(country_of("join my channel"), "");
    }

    #[test]
    fn fragments_are_decoded() {
        assert_eq!(percent_decode("My%20Server%F0%9F%87%A9%F0%9F%87%AA"), "My Server🇩🇪");
        assert_eq!(percent_decode("100%"), "100%");
    }

    #[test]
    fn names_never_carry_the_label() {
        assert_eq!(public_name(2), "Freeport 3");
    }
}
