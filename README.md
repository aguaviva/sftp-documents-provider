sftp-documents-provider
=======================

`SFTP Documents Provider` is an Android app to provide access to a remote folder using SFTPS.

Disclaimer 
----------

This is a proof of concept created in a few days. It works but please be gentle. Also I am learning as I go, feedback is welcome ;) 

Features
--------

- file random access
- delete/remove
- remote copying (without a roundtrip)
- move

Notes
-----

- The interface is not very polished but PRs are welcome!!
- Remember to log in using the overflow menu
- Auth mode uses RSA private keys
  - Your private key must begin with `-----BEGIN RSA PRIVATE KEY----- `
  - OpenSSH keys are not supported
  - The app only asks for the private key; install its matching public key on the server
  - See [README_SSH_KEYS.md](README_SSH_KEYS.md) for conversion and import steps
  - Add keys using the Overflow menu that (not sure why) shows up in the overflow menu on the toolbar at the bottom of screen (help!)
- Displaying thumbnails in remote connections might be very slow, disable this in your favourite file manager.     

Pre-requisites
--------------

- Android SDK 34 with its license accepted and SDK directory writable by the build user
- Android NDK 26.1.10909125 and CMake 3.22.1 (Gradle can install these when the SDK is configured)
- Internet access for the libssh2 submodule and native dependency downloads

Build
-----

Initialize the libssh2 submodule once after cloning:

```sh
git submodule update --init --recursive
```

Then build the debug APK with one Gradle command:

```sh
ANDROID_HOME=/path/to/Android/Sdk \
ANDROID_SDK_ROOT=/path/to/Android/Sdk \
./gradlew :Application:assembleDebug
```

The CMake build runs `Application/src/main/cpp/cross-compile.sh` to download and cross-compile libgpg-error and libgcrypt, builds libssh2 from the submodule, and packages the native libraries in the APK. The APK is written to `Application/build/outputs/apk/debug/Application-debug.apk`.

Credits
--------

- This project uses these great libs:
  - libssh2 
  - libgcrypt
  - libgpg-error
-  The document provider has been heavily based on [Google storage provider samples][1]

[1]: https://github.com/android/storage
