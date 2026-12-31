# IntelliJ Platform plugin (placeholder scaffold)

Minimal IntelliJ Platform plugin that holds the plugin ID
`io.github.hchasezhang.humanreviewmarker` on JetBrains Marketplace. JetBrains Marketplace is
shared by every IDE built on the IntelliJ Platform, and this plugin depends only on
`com.intellij.modules.platform`, so the same package covers IntelliJ IDEA, PyCharm,
GoLand, WebStorm, and other IntelliJ Platform-based IDEs. It currently only adds a
`Tools > Human Review Marker Preview` action that shows an early-preview notice.

## Requirements

- JDK 21 (the plugin compiles against IntelliJ IDEA Community 2024.2, which uses Java 21)
- Gradle Wrapper pins Gradle 9.9.4 (required by IntelliJ Platform Gradle Plugin 2.20.x)

## Build

```sh
cd integrations/intellij
./gradlew buildPlugin      # Windows: gradlew.bat buildPlugin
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
