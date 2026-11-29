# Android's public test key

`platform.pk8` and `platform.x509.pem` come unchanged from AOSP,
`build/target/product/security` (android.googlesource.com/platform/build). They are public: every
AOSP checkout has them. `platform.p12` is the same key for Gradle (password `android`).

Firmware built without its own keys ("test-keys") is signed with this key. An app signed with it
then gets system rights on that firmware; the launcher uses them to embed the map and to switch
apps off without root. On any other device it is just an ordinary signing key.

Check a unit: its platform certificate should have SHA-256
`c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`:

    adb pull /system/framework/framework-res.apk
    apksigner verify --print-certs framework-res.apk | grep SHA-256
