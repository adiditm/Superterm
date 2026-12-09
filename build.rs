use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

/// Turn CARGO_PKG_VERSION into the two forms a VERSIONINFO block needs:
/// the comma-separated 4-tuple for FILEVERSION, and a dotted string for the
/// StringFileInfo values. A pre-release suffix such as "0.1.2-rc1" keeps only
/// its numeric part, since FILEVERSION accepts nothing else.
fn version_fields(pkg_version: &str) -> (String, String) {
    let mut parts = [0u16; 4];
    for (slot, raw) in parts.iter_mut().zip(pkg_version.split('.')) {
        let digits: String = raw.chars().take_while(char::is_ascii_digit).collect();
        *slot = digits.parse().unwrap_or(0);
    }
    (
        format!("{},{},{},{}", parts[0], parts[1], parts[2], parts[3]),
        format!("{}.{}.{}.{}", parts[0], parts[1], parts[2], parts[3]),
    )
}

/// Fill the placeholders in app.rc and stage the result in OUT_DIR, so the
/// checked-in template never carries a version or a machine-specific path.
fn render_rc(manifest_dir: &Path, out_dir: &Path) -> Option<PathBuf> {
    let pkg_version = env::var("CARGO_PKG_VERSION").unwrap_or_else(|_| "0.0.0".to_string());
    let (file_version, version_string) = version_fields(&pkg_version);

    // Forward slashes: accepted by both windres and rc.exe, and they avoid the
    // backslash escaping that RC string literals would otherwise need.
    let icon_path = manifest_dir
        .join("app.ico")
        .display()
        .to_string()
        .replace('\\', "/");

    let template = match fs::read_to_string(manifest_dir.join("app.rc")) {
        Ok(t) => t,
        Err(e) => {
            println!("cargo:warning=failed to read app.rc: {}", e);
            return None;
        }
    };
    let rendered = template
        .replace("@ICON@", &icon_path)
        .replace("@FILEVERSION@", &file_version)
        .replace("@VERSION@", &version_string);

    let rc_path = out_dir.join("app.rc");
    match fs::write(&rc_path, rendered) {
        Ok(()) => Some(rc_path),
        Err(e) => {
            println!("cargo:warning=failed to write generated app.rc: {}", e);
            None
        }
    }
}

/// GNU toolchain: windres straight to a COFF object the linker can take.
///
/// Kept separate from the MSVC path because windres needs w64devkit's gcc as
/// its preprocessor, which only this code knows how to point it at.
fn compile_gnu(rc_path: &Path, out_dir: &Path) {
    let res_obj = out_dir.join("app_res.o");
    let mut cmd = Command::new("windres");
    cmd.arg(rc_path).args(["-O", "coff", "-o"]).arg(&res_obj);

    // Provide w64devkit/bin only to windres subprocess so it finds gcc preprocessor
    if let Ok(userprofile) = env::var("USERPROFILE") {
        let mingw_bin = PathBuf::from(userprofile).join("w64devkit").join("bin");
        if mingw_bin.exists() {
            let current_path = env::var("PATH").unwrap_or_default();
            cmd.env("PATH", format!("{};{}", mingw_bin.display(), current_path));
        }
    }

    match cmd.status() {
        Ok(status) if status.success() && res_obj.exists() => {
            println!("cargo:rustc-link-arg={}", res_obj.display());
        }
        Ok(status) => {
            println!("cargo:warning=windres exited with status: {}", status);
        }
        Err(e) => {
            println!("cargo:warning=failed to run windres: {}", e);
        }
    }
}

fn main() {
    println!("cargo:rerun-if-changed=app.rc");
    println!("cargo:rerun-if-changed=app.ico");
    println!("cargo:rerun-if-env-changed=CARGO_PKG_VERSION");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os != "windows" {
        return;
    }

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR not set"));
    let manifest_dir =
        PathBuf::from(env::var("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR not set"));

    let rc_path = match render_rc(&manifest_dir, &out_dir) {
        Some(p) => p,
        None => return,
    };

    match env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default().as_str() {
        "gnu" => compile_gnu(&rc_path, &out_dir),
        // MSVC needs rc.exe from the Windows SDK, which is not on PATH without
        // vcvars; embed-resource locates it (and handles cross-compiled
        // targets such as aarch64). This is the path CI builds take, so a
        // failure here means released binaries lose their icon and version
        // info entirely: say so loudly rather than linking a bare exe.
        "msvc" => {
            let result = embed_resource::compile(&rc_path, embed_resource::NONE);
            if let Err(e) = result.manifest_required() {
                println!("cargo:warning=resource compilation failed: {}", e);
                println!("cargo:warning=the binary will have no icon and no version info");
            }
        }
        other => {
            println!("cargo:warning=unknown target env {:?}; skipping resources", other);
        }
    }
}
