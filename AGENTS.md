# AGENTS.md

Guidance for AI coding agents working in this repository.

## What this project is

Sekret is a Kotlin compiler plugin that hides data class and value class properties in the generated `toString()`. Properties annotated with `@Secret` (or a configured custom annotation) are replaced with a mask, `■■■` by default.

A masking failure prints a secret in plaintext, usually without any warning. When behaviour is uncertain, prefer the mask over the value.

## Commands

```bash
# Tests for every module except :sample-kmp
./gradlew test

# :sample-kmp on the JVM; `test` does not run these
./gradlew :sample-kmp:jvmTest

# Everything, including the iOS simulator tests (needs macOS)
./gradlew check

# One module, or one test class
./gradlew :kotlin-plugin:test
./gradlew :kotlin-plugin:test --tests "SekretPluginTest"

# Publish to the local Maven repository. Needs a configured signing key,
# and fails with "No configured signatory" without one
./gradlew publishToMavenLocal
```

Apple targets are skipped on other hosts. CI runs `test` on Linux and `check` on macOS, so say in the pull request if you could not run the iOS tests.

## Modules

- **`:annotation`**: the `@Secret` annotation, published as `sekret-annotation`. JVM only.
- **`:kotlin-plugin`**: the compiler plugin, published as `sekret-kotlin-plugin`.
- **`:gradle-plugin`**: the Gradle plugin `net.afanasev.sekret`, which wires the compiler plugin into JVM, Android JVM and Kotlin/Native compilations.
- **`:sample`**: JVM usage example, with tests.
- **`:sample-kmp`**: multiplatform usage example, with tests that run on the JVM and iOS.
- **`buildSrc/`**: convention plugins shared by the modules, and the Kotlin version.

Both samples load the compiler plugin's jar directly. They do not exercise the Gradle plugin, so changes there need their own tests in `:gradle-plugin`.

## How it works

1. `SekretGradlePlugin` registers the `sekret` extension and passes `mask`, `enabled` and `annotations` to the compiler as `SubpluginOption`s.
2. `SekretCommandLineProcessor` stores those options in the `CompilerConfiguration` under the `SekretOptions` keys.
3. `SekretCompilerPluginRegistrar` registers `SekretGenerationExtension`, an `IrGenerationExtension`, unless the plugin is disabled.
4. `SekretGenerationExtension` rewrites `toString()` in data classes and value classes:
   - Annotated class: the body becomes `"ClassName(■■■)"`.
   - Annotated property: the body is rebuilt with that value masked.
   - Annotation with `search` and `replacement`: a value matching the whole pattern is rewritten, and any other value gets the mask.
   - Annotation on any other class, or its property: nothing is rewritten, and a compiler warning is reported.

## Rules to keep

- Only the compiler-generated, parameterless `toString()` is rewritten. User-defined overrides and overloads such as `toString(x: Int)` stay as written.
- A replacement that refers to `$0` or to a missing group falls back to the mask with a compiler warning.
- Metadata (`common`) compilations are excluded on purpose. Code in `commonMain` is masked by each platform compilation.
- Kotlin dependencies in `:gradle-plugin` stay `compileOnly`. Publishing them as runtime dependencies breaks consumers (#90).
- Published code targets Java 17.

## Making changes

- Add a regression test for each masking fix. Compiler behaviour belongs in `kotlin-plugin/src/test/kotlin/SekretPluginTest.kt`, which compiles source snippets and checks the resulting `toString()`.
- The compiler plugin uses unstable Kotlin compiler APIs. The Kotlin version is set twice in `buildSrc/build.gradle.kts`; change both together, and move `dev.zacsweers.kctfork` to a release that supports that version.
- Update `README.md` when options, supported targets or output change.
- `group` and `version` are set only in the root `build.gradle.kts`.
- Do not publish artifacts or change the version unless asked.
