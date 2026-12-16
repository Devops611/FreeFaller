# Freefall Android — Start-to-Build Guide

This guide walks through opening, building, testing, and running `/root/Freefall_Phone_Source/freefall-android` on an Android device or emulator.

---

## 1. Prerequisites

- **Android Studio** (Ladybug / 2024.2+ recommended) or **Android SDK Command-Line Tools**
- **JDK 17** (configured as Gradle JDK)
- **Android SDK Platform 35** (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`)
- **Physical Android Device** (API 26+, recommended for `MediaProjection` + `AccessibilityService` testing) or Android Emulator (API 33–35)

---

## 2. Project Setup & First Build

1. **Open the project in Android Studio:**
   - Open `/root/Freefall_Phone_Source/freefall-android` (select `settings.gradle.kts`).
   - Wait for Gradle Sync to download AGP `8.7.3`, Kotlin `2.1.0`, Compose BOM `2024.12.01`, OkHttp `4.12.0`, and AndroidX dependencies from `gradle/libs.versions.toml`.

2. **Generate Gradle Wrapper (if building from CLI without Android Studio):**
   If `gradlew` is not present yet, generate it once with a local Gradle installation or Android Studio's Gradle sync:
   ```bash
   cd /root/Freefall_Phone_Source/freefall-android
   gradle wrapper --gradle-version 8.9
   ```

3. **Run JVM Unit Tests:**
   ```bash
   ./gradlew :app:testDebugUnitTest
   ```
   This runs `app/src/test/java/ai/freefall/android/CoreLogicTest.kt` (`Mapping`, `LineParser`, `FrameGate`, `SafetyGate`).

4. **Build Debug APK:**
   ```bash
   ./gradlew :app:assembleDebug
   ```
   Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

---

## 3. Installing & Granting Runtime Permissions

1. **Install on Device / Emulator:**
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

2. **Enable Accessibility Service (Required before Capture):**
   - Open **Freefall** on the device.
   - Tap **1. Accessibility** → enable **Freefall Automation & Privacy Guard**.
   - *Why required first:* `SecureFieldMask` fails closed and holds all frames whenever `FreefallAccessibilityService` is disconnected.

3. **Grant Notification Permission (Android 13+):**
   - Allow notifications so `ScreenCaptureService` can display its active foreground notification.

4. **Start Screen Capture:**
   - Tap **2. Start Capture** and approve the Android **Screen Cast / MediaProjection** system consent dialog.
   - Once approved, `OverlayController` displays the floating **STOP Freefall** pill.

---

## 4. Production Release Build Checklist

1. Create a release keystore:
   ```bash
   keytool -genkey -v -keystore freefall-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias freefall
   ```
2. Configure `signingConfigs.release` in `app/build.gradle.kts` (read passwords from environment variables or `local.properties`, **never** commit keystore passwords).
3. Enable R8 minification & resource shrinking in `app/build.gradle.kts`:
   ```kotlin
   isMinifyEnabled = true
   isShrinkResources = true
   ```
4. Build the release AAB/APK:
   ```bash
   ./gradlew :app:bundleRelease
   ```
