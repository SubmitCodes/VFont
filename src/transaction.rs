use serde::{Deserialize, Serialize};
use std::fs;
use std::io::Read;
use std::os::unix::fs::MetadataExt;
use std::path::Path;

pub const ACTIVE: &str = "/data/vfonts/VivoFont.ttf";
pub const ROBOTO: &str = "/system/fonts/Roboto-Regular.ttf";

pub fn allowed_config(path: &str) -> bool {
    matches!(
        path,
        "/system/etc/fonts_online.xml" | "/system/etc/fonts_default.xml"
    )
}

fn strip_between(input: &str, open: &str, close: &str) -> Option<String> {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;

    while let Some(start) = rest.find(open) {
        out.push_str(&rest[..start]);
        let after = &rest[start + open.len()..];
        let end = after.find(close)?;
        rest = &after[end + close.len()..];
    }
    out.push_str(rest);
    Some(out)
}

pub fn fonts_xml_references_vivo_font(xml: &str) -> bool {
    let Some(no_comments) = strip_between(xml, "<!--", "-->") else {
        return false;
    };
    let Some(cleaned) = strip_between(&no_comments, "<![CDATA[", "]]>") else {
        return false;
    };

    let mut in_familyset = 0usize;
    let mut in_family = 0usize;
    let mut cursor = cleaned.as_str();

    while let Some(lt) = cursor.find('<') {
        cursor = &cursor[lt + 1..];
        let Some(gt) = cursor.find('>') else {
            break;
        };
        let tag = &cursor[..gt];
        cursor = &cursor[gt + 1..];

        let trimmed = tag.trim();
        if trimmed.is_empty() || trimmed.starts_with('?') || trimmed.starts_with('!') {
            continue;
        }

        let closing = trimmed.starts_with('/');
        let self_closing = !closing && trimmed.ends_with('/');
        let name_part = trimmed.trim_start_matches('/').trim_end_matches('/');
        let name = name_part.split_whitespace().next().unwrap_or("");

        match (closing, self_closing, name) {
            (false, false, "familyset") => in_familyset += 1,
            (true, _, "familyset") => in_familyset = in_familyset.saturating_sub(1),
            (false, false, "family") if in_familyset > 0 => in_family += 1,
            (true, _, "family") => in_family = in_family.saturating_sub(1),
            (false, false, "font") if in_familyset > 0 && in_family > 0 => {
                let Some(close) = cursor.find("</font>") else {
                    break;
                };
                let body = &cursor[..close];
                let direct_text = body.split('<').next().unwrap_or("").trim();
                if direct_text == "VivoFont.ttf" {
                    return true;
                }
                cursor = &cursor[close + 7..];
            }
            _ => {}
        }
    }

    false
}

pub fn system_fonts_xml_ok(path: &Path) -> bool {
    const MAX_XML_BYTES: u64 = 2 * 1024 * 1024;

    if fs::read_link(path).is_ok_and(|p| p.to_str() == Some("/data/vfonts/fonts.xml")) {
        return true;
    }

    let Ok(meta) = fs::symlink_metadata(path) else {
        return false;
    };
    if !meta.file_type().is_file() || meta.len() > MAX_XML_BYTES {
        return false;
    }

    let Ok(file) = fs::File::open(path) else {
        return false;
    };
    let Ok(opened) = file.metadata() else {
        return false;
    };
    if !opened.file_type().is_file() || opened.dev() != meta.dev() || opened.ino() != meta.ino() {
        return false;
    }

    let mut bytes = Vec::new();
    if file.take(MAX_XML_BYTES + 1).read_to_end(&mut bytes).is_err() {
        return false;
    }
    if bytes.len() as u64 > MAX_XML_BYTES {
        return false;
    }

    std::str::from_utf8(&bytes).is_ok_and(fonts_xml_references_vivo_font)
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct FontState {
    pub target: String,
    pub sha256: String,
}

pub fn hex(value: &str, size: usize) -> bool {
    value.len() == size
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

pub fn allowed_system_font(path: &str) -> bool {
    let Some(name) = path.strip_prefix("/system/fonts/") else {
        return false;
    };
    !name.is_empty()
        && name.len() <= 120
        && !name.contains("..")
        && name != "VivoFont.ttf"
        && name.ends_with(".ttf")
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "_-.".contains(c))
}

pub fn system_font(
    active: Option<&str>,
    recorded: &str,
    exists: impl Fn(&str) -> bool,
) -> Result<String, String> {
    if exists(ROBOTO) {
        return Ok(ROBOTO.into());
    }
    active
        .filter(|path| allowed_system_font(path))
        .or_else(|| (allowed_system_font(recorded) && exists(recorded)).then_some(recorded))
        .map(str::to_owned)
        .ok_or_else(|| "System default font is unavailable.".into())
}

pub fn allowed_target(path: &str) -> bool {
    if allowed_system_font(path) {
        return true;
    }
    let Some(name) = path.strip_prefix("/data/vfonts/") else {
        return false;
    };
    !name.is_empty()
        && name.len() <= 200
        && !name.contains("..")
        && name != "VivoFont.ttf"
        && name.ends_with(".ttf")
        && name
            .chars()
            .all(|c| c.is_alphanumeric() || "_-. ".contains(c))
}

pub fn restore_target(recorded: &str, readable: impl Fn(&str) -> bool) -> Result<String, String> {
    [recorded, ROBOTO]
        .into_iter()
        .find(|path| allowed_system_font(path) && readable(path))
        .map(str::to_owned)
        .ok_or_else(|| {
            "A verified system default font could not be saved or read. No font changes were made."
                .into()
        })
}

pub fn quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

pub fn source(tx: &str) -> Result<String, String> {
    if !hex(tx, 32) {
        return Err("Invalid transaction ID.".into());
    }
    Ok(format!("/storage/emulated/0/Download/fontlab-{tx}.ttf"))
}

pub fn probe_source(tx: &str) -> Result<String, String> {
    if !hex(tx, 32) {
        return Err("Invalid transaction ID.".into());
    }
    Ok(format!(
        "/storage/emulated/0/Download/fontlab-probe-{tx}.tmp"
    ))
}

pub fn probe_script(tx: &str, hash: &str) -> Result<String, String> {
    if !hex(tx, 32) || !hex(hash, 64) {
        return Err("Invalid probe transaction.".into());
    }
    let result = format!(
        "[ \"$(id -u)\" = 1000 ] || exit 1;P={};D='/data/vfonts/fontlab-probe-{tx}';[ -f $P ] && [ ! -L $P ] && [ \"$(sha256sum $P | cut -d' ' -f1)\" = {} ] || exit 1;mkdir $D && rmdir $D || exit 1;",
        quote(&probe_source(tx)?),
        quote(hash),
    );
    if result.len() > 3400 {
        return Err("Probe transaction is too long.".into());
    }
    Ok(result)
}

pub fn candidate(hash: &str) -> Result<String, String> {
    if !hex(hash, 64) {
        return Err("Invalid font checksum.".into());
    }
    Ok(format!("/data/vfonts/fontlab-{hash}.ttf"))
}

/// Only the font directory link and a verified, separately named copy may be written.
pub fn script(from: &FontState, to: &FontState, tx: &str, stage: bool) -> Result<String, String> {
    if !allowed_target(&from.target)
        || !allowed_target(&to.target)
        || !hex(&from.sha256, 64)
        || !hex(&to.sha256, 64)
        || !hex(tx, 32)
    {
        return Err("Unexpected font path, checksum or transaction ID.".into());
    }
    if stage && to.target != candidate(&to.sha256)? {
        return Err("Only a separate VFont copy can be staged.".into());
    }
    if !stage && !allowed_system_font(&to.target) {
        return Err("Restore only targets a verified system font.".into());
    }
    let mut result = format!(
        "[ \"$(id -u)\" = 1000 ] || exit 1;A={};D={};F={};T='/data/vfonts/fontlab-link-{tx}.tmp';K='/data/vfonts/fontlab-tx-{tx}';[ -e $K ] && exit 0;mkdir $K || exit 1;[ -L $A ] && [ ! -L $D ] && [ ! -e $T ] && [ ! -L $T ] || exit 1;",
        quote(ACTIVE), quote(&to.target), quote(&from.target));
    result += &format!("[ \"$(readlink $A)\" = \"$F\" ] && [ \"$(sha256sum $A | cut -d' ' -f1)\" = {} ] || exit 1;", quote(&from.sha256));
    if stage {
        result += &format!("S={};[ \"$(sha256sum $S | cut -d' ' -f1)\" = {} ] || exit 1;if [ ! -e $D ];then (set -C;cat $S >$D) && chmod 644 $D || exit 1;fi;", quote(&source(tx)?), quote(&to.sha256));
    }
    result += &format!("[ -f $D ] && [ ! -L $D ] && [ \"$(sha256sum $D | cut -d' ' -f1)\" = {} ] && [ \"$(readlink $A)\" = \"$F\" ] && [ \"$(sha256sum $A | cut -d' ' -f1)\" = {} ] || exit 1;if ln -s \"$D\" $T && mv -fT $T $A;then case \"$F\" in /data/vfonts/fontlab-*.ttf) [ \"$F\" != \"$D\" ] && rm -f \"$F\";; esac;rmdir $K 2>/dev/null || true;else rm -f $T 2>/dev/null;rmdir $K 2>/dev/null;exit 1;fi;", quote(&to.sha256), quote(&from.sha256));
    if result.len() > 3400 {
        return Err("Font transaction is too long.".into());
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn parses_real_vivo_font_entries_and_ignores_comments() {
        let valid = r#"
        <familyset>
          <family name="sans-serif">
            <font weight="400" style="normal">VivoFont.ttf
              <axis tag="wght" stylevalue="400" />
            </font>
          </family>
        </familyset>"#;
        assert!(fonts_xml_references_vivo_font(valid));
        assert!(fonts_xml_references_vivo_font(
            "<familyset><family><font>VivoFont.ttf</font></family></familyset>"
        ));

        let commented = "<familyset><family><!-- <font>VivoFont.ttf</font> --><font>Roboto-Regular.ttf</font></family></familyset>";
        assert!(!fonts_xml_references_vivo_font(commented));
        let cdata = "<familyset><family><![CDATA[<font>VivoFont.ttf</font>]]></family></familyset>";
        assert!(!fonts_xml_references_vivo_font(cdata));
        assert!(!fonts_xml_references_vivo_font("<font>VivoFont.ttf</font>"));
        assert!(!fonts_xml_references_vivo_font("<familyset><font>VivoFont.ttf</font></familyset>"));
        assert!(!fonts_xml_references_vivo_font("<familyset><family><fontconfig>VivoFont.ttf</fontconfig></family></familyset>"));
        assert!(!fonts_xml_references_vivo_font("<familyset><family><font attr=\"VivoFont.ttf\"/></family></familyset>"));
        assert!(!fonts_xml_references_vivo_font("<familyset><family><font>OtherVivoFont.ttf</font></family></familyset>"));
    }

    #[test]
    fn rejects_unexpected_symlink_and_accepts_regular_xml() {
        let dir = std::env::temp_dir().join(format!("vfont-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let target = dir.join("real.xml");
        fs::write(&target, "<familyset><family><font weight=\"400\">VivoFont.ttf</font></family></familyset>").unwrap();
        assert!(system_fonts_xml_ok(&target));

        let bad_link = dir.join("bad_link.xml");
        symlink(&target, &bad_link).unwrap();
        assert!(!system_fonts_xml_ok(&bad_link));

        let good_link = dir.join("good_link.xml");
        symlink("/data/vfonts/fonts.xml", &good_link).unwrap();
        assert!(system_fonts_xml_ok(&good_link));

        let _ = fs::remove_dir_all(&dir);
    }
}
