//! Script de compilación de Cargo (`build.rs`).
//! Enlaza dinámicamente las librerías nativas del sistema Android (NDK API 28+)
//! únicamente cuando el target de compilación es Android (`target_os = "android"`),
//! permitiendo ejecutar `cargo check` y `cargo test` en el host sin errores de enlazado.

fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "android" {
        println!("cargo:rustc-link-lib=android");
        println!("cargo:rustc-link-lib=mediandk");
        println!("cargo:rustc-link-lib=aaudio");
        println!("cargo:rustc-link-lib=log");
        println!("cargo:rustc-link-lib=EGL");
        println!("cargo:rustc-link-lib=GLESv2");
    }
}
