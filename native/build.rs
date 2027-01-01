//! Builds astcenc for the target: NEON on the phone, AVX2 where the tests run.
fn main() {
    let arch = std::env::var("CARGO_CFG_TARGET_ARCH").unwrap();
    let os = std::env::var("CARGO_CFG_TARGET_OS").unwrap();
    let mut build = cc::Build::new();
    build.cpp(true).std("c++17").opt_level(3).warnings(false).include("astcenc");
    let mut sources: Vec<_> = std::fs::read_dir("astcenc")
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|it| it == "cpp"))
        .collect();
    sources.sort();
    build.files(sources).file("cpp/astc.cpp");
    let neon = arch == "aarch64";
    for (name, on) in [("NEON", neon), ("SVE", false), ("X86_GATHERS", false)] {
        build.define(&format!("ASTCENC_{name}"), if on { "1" } else { "0" });
    }
    build.define("ASTCENC_SSE", if neon { "0" } else { "41" });
    build.define("ASTCENC_AVX", if neon { "0" } else { "2" });
    build.define("ASTCENC_POPCNT", if neon { "0" } else { "1" });
    build.define("ASTCENC_F16C", if neon { "0" } else { "1" });
    build.define("ASTCENC_NO_INVARIANCE", "1");
    if neon {
        build.flag("-fno-exceptions").flag("-fno-rtti");
        build.flag("-ffp-contract=fast").flag("-fno-math-errno").flag("-fvisibility=hidden");
    } else {
        build.flag_if_supported("/arch:AVX2").flag_if_supported("-mavx2").flag_if_supported("-mpopcnt");
        build.flag_if_supported("-mf16c").flag_if_supported("-mfma").flag_if_supported("/EHsc");
    }
    if os == "android" {
        // Only what astcenc uses of it ends up in the library.
        build.cpp_link_stdlib(None);
        println!("cargo:rustc-link-lib=static=c++_static");
        println!("cargo:rustc-link-lib=static=c++abi");
    }
    build.compile("astcenc");
    println!("cargo:rerun-if-changed=astcenc");
    println!("cargo:rerun-if-changed=cpp");
    println!("cargo:rerun-if-changed=build.rs");
}
