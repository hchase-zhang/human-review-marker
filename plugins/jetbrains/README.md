# JetBrains plugin (placeholder scaffold)

Minimal IntelliJ Platform plugin used to hold the plugin ID
`io.github.hchasezhang.humanreviewmarker` on JetBrains Marketplace. It only adds a
`Tools > Human Review Marker Preview` action that shows an early-preview notice.

## Requirements

- JDK 21 (the plugin compiles against IntelliJ IDEA Community 2024.2, which uses Java 21)
- Gradle 9.x (required by IntelliJ Platform Gradle Plugin 2.20.x)

## Build

```sh
cd plugins/jetbrains
gradle wrapper --gradle-version 9.9.4   # once, to keep the wrapper in the repository
gradle buildPlugin
```

The distributable archive is written to `build/distributions/human-review-marker-0.1.0.zip`.

## First upload (reserve the ID)

1. Go to <https://plugins.jetbrains.com/plugin/add> and sign in with your JetBrains Account.
2. Create or select the vendor profile (Vendor ID `hchase-zhang`, non-trader).
3. Upload `build/distributions/human-review-marker-0.1.0.zip`.
4. Enable **Hidden** so the plugin is not listed until the real implementation is ready.
5. Select the MIT license, link the source repository
   <https://github.com/hchase-zhang/human-review-marker>, and choose relevant tags.
6. Submit for review. After approval, unhide it with **Publish Plugin** when the feature works.
