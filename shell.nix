# Development shell for Zagal (Kotlin/Compose Android app + Zig libghostty-vt JNI).
# Run with `nix-shell` from the repo root.
{
  pkgs ? import <nixpkgs> {
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  },
}:

let
  ndkVersion = "27.1.12297006";
  buildToolsVersion = "37.0.0";
  android = pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "37" ];
    buildToolsVersions = [
      "36.0.0"
      buildToolsVersion
    ];
    includeNDK = true;
    ndkVersions = [ ndkVersion ];
    includeEmulator = false;
    includeSystemImages = false;
  };
  androidSdkRoot = "${android.androidsdk}/libexec/android-sdk";
  aapt2 = "${androidSdkRoot}/build-tools/${buildToolsVersion}/aapt2";
in
pkgs.mkShell {
  nativeBuildInputs = with pkgs; [
    jdk21
    zig_0_17
    android.androidsdk
  ];

  JAVA_HOME = "${pkgs.jdk21.home}";
  ANDROID_HOME = androidSdkRoot;
  ANDROID_SDK_ROOT = androidSdkRoot;
  ANDROID_NDK_HOME = "${androidSdkRoot}/ndk/${ndkVersion}";
  # Gradle downloads a dynamically-linked aapt2 from Maven that fails on NixOS;
  # point AGP at the Nix-patched aapt2 from the composed SDK instead.
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${aapt2}";

  shellHook = ''
    export PATH="${androidSdkRoot}/platform-tools:${androidSdkRoot}/build-tools/${buildToolsVersion}:$PATH"
  '';
}
