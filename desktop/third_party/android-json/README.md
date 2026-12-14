# Android's `org.json`

These six files are Android's own `org.json` implementation, copied unmodified from the
Android Open Source Project (`platform/libcore`, tag `android-14.0.0_r1`,
`json/src/main/java/org/json/`). They are licensed under the Apache License 2.0; each file
keeps its original header.

The PC build compiles the same engine sources as the Android app. Using the implementation
the app runs on a phone keeps parsing identical on both: duplicate keys, number coercion
and `null` handling differ between `org.json` implementations.
