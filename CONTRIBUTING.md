# Contributing to ShelfPulse AI

ShelfPulse AI is an Android inventory-counting project. Small, focused changes are easier to review than broad rewrites. For setup and architecture, start with the [README](README.md).

## Choose and prepare a change

- Check [open issues](https://github.com/tahadeab-ai/shelf-pulse-ai/issues) and [pull requests](https://github.com/tahadeab-ai/shelf-pulse-ai/pulls) for related work.
- For a bug report, give the app version, Android version, device or emulator type, selected mode, expected result, and actual result. Use synthetic barcodes, prices, and stock counts; do not attach private inventory, customer data, credentials, or unredacted logs.
- Do not post vulnerability details or credentials in a public issue. Use GitHub private vulnerability reporting if available or ask a maintainer for a private channel without including sensitive details.

## Test the smallest relevant change

Use JDK 17 and the Android build setup in the [README](README.md). In a prepared checkout, run the same Gradle commands as [Android CI](.github/workflows/android-ci.yml):

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

For native tracking changes, include the C++ ByteTrack regression job result from Android CI. For UI changes, identify the checked screen, language and viewport or device. Where relevant, cover English LTR and Arabic RTL, large text, and TalkBack focus and labels. If you could not use a device or emulator, say so. For model performance claims, include reproducible input, hardware, settings and measurements.

## Open a pull request

Describe the problem, what changed, and how you verified it. Include the commit or CI run and any remaining limitations. Use authentic screenshots and preserve upstream copyright and attribution; do not add contributor names without evidence.

The [source license](LICENSE) does not establish rights to every model or asset. Check the [model card](docs/MODEL_CARD.md) before proposing new weights or bundled artifacts. Do not attach APKs or publish a release as part of a routine contribution. Passing CI does not validate production signing or device behavior.
