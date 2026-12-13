# Installation

Gapless is on Maven Central:

```kotlin
dependencies {
    implementation("io.screenly.labs:gapless:2026.12.0")
}
```

Up to 0.2.0 the library was published as `io.github.514sid:gapless`. From 2026.11.0 it is `io.screenly.labs:gapless`, with [calendar versions](../../VERSIONING.md) like the other Screenly Labs projects. From 2026.12.0 the Kotlin package moved from `io.github._514sid.gapless` to `io.screenly.labs.gapless` (2026.11.0 still used the old package). When upgrading, change your imports along with the dependency.

## Other repositories

### GitHub Packages

GitHub Packages requires a token even for public packages:

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/Screenly-Labs/gapless")
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}
```

### JitPack

```kotlin
repositories {
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("com.github.Screenly-Labs:gapless:v2026.12.0")
}
```
