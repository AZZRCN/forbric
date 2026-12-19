# Forbric

**Fabric mods on NeoForge, without a Fabric loader.**

Forbric reimplements the Fabric API surface natively on NeoForge (Minecraft 26.2 / NeoForge
26.2.0.88). It does not patch Minecraft and it does not ship a Fabric loader: each Fabric API
module is rebuilt on NeoForge's own mechanisms -- access transformers, Mixin, the NeoForge event
bus, interface injection -- while the published Fabric API surface is kept unchanged, so a
Fabric mod runs without source changes.

> **ALPHA** -- snapshot of 2026-12-19. Work in progress, expect breakage. Read
> [What is verified](#what-is-verified-2026-12-19) and [Limits](#limits) before relying on it.

## What is in this repository

| Path | What it is |
|---|---|
| `platform/bootstrap/` | the bootstrap: turns Fabric mod jars/descriptors into something the NeoForge game layer loads. Builds `forbric-bootstrap.jar` and `forbric-startup-agent.jar`. |
| `platform/fabric-api-native/` | the native Fabric API: 44 modules, each with its own Fabric mod jar (`fabric-*.jar`), plus the plain-`javac` build script. |
| `platform/neoforge/` | the NeoForge-specific layer: class loading, transform pipeline, access-widener translation, mixin support, host bridges. Builds `forbric-platform-neoforge.jar`. |
| `toolkit/` | a standalone NeoForge client mod (in-game universal data editor), independent of `platform/`. |
| `forbric/` | the loader/API indexer and analyser (generates `manifest/`). |
| `faststartup/` | a startup-time experiment. |
| `manifest/` | generated hook manifests used by the indexer. |

Only working code is published here. The acceptance harness, its evidence, test mods and the
third-party mod jars / modpacks used while developing are **not** in this repository.

## Build

Windows + JDK 25 (`java` on `PATH` or `JAVA_HOME` set). Only Windows was tested.

```powershell
platform\bootstrap\gradlew.bat jar
platform\neoforge\gradlew.bat jar
powershell -NoProfile -ExecutionPolicy Bypass -File platform\fabric-api-native\build.ps1
```

Outputs:

| Artifact | Where |
|---|---|
| `forbric-bootstrap.jar` | `platform\bootstrap\build\libs\` |
| `forbric-startup-agent.jar` | `platform\bootstrap\build\libs\` (optional, see below) |
| `forbric-platform-neoforge.jar` | `platform\neoforge\build\libs\` |
| 45 x `fabric-*.jar` | `platform\fabric-api-native\bin\dist\` |

`build.ps1` compiles with plain `javac`, packages each Fabric API module as a Fabric mod jar
and runs the per-member contract check against the upstream Fabric API jars.

## How to use the build artifacts

1. Have a **Minecraft 26.2** game directory with **NeoForge 26.2.0.88** installed (the official
   NeoForge installer creates the profile). Launch it once so the libraries and the patched
   game jar exist.
2. Copy into the game directory's `mods\` folder:
   * `forbric-bootstrap.jar`
   * `forbric-platform-neoforge.jar`
   * all `fabric-*.jar` from `platform\fabric-api-native\bin\dist\` (the native Fabric API;
     do **not** also install the upstream Fabric API jars)
   * the Fabric mods you want to run
3. Launch the NeoForge 26.2.0.88 profile with this JVM argument added:

   ```
   -Dforbric.bootstrap.gameClasses=<game dir>\libraries\net\neoforged\minecraft-client-patched\26.2.0.88\minecraft-client-patched-26.2.0.88.jar
   ```

   Optionally also add `-javaagent:<path>\forbric-startup-agent.jar=<game dir>`. The agent is a
   recorder (startup screens/failures go to `<game dir>\.forbric\`); it is not needed to play.

No Fabric loader and no upstream Fabric API installation are needed: the built `fabric-*.jar`
files are Forbric's own implementations and provide the Fabric mod ids.

## What is verified (2026-12-19)

These numbers come from the project's own acceptance harness and a real client run on the
authors' machine; the harness/evidence are not included in this repository.

* **Acceptance gate: 9/9, zero skipped** (one full run, 358.9 s).
* **Startup**: 16.68 s against a 30.54 s budget (vanilla control 1.768 s, same machine).
* **End to end**: Minecraft 26.2 + NeoForge 26.2.0.88, a 165-mod Fabric pack (253 jars):
  opens a world that passed BCLib's data fixer, joins, dwells 180 s, generates brand-new
  terrain at 16,000 / 16,000 (new region files), with zfastnoise enabled and Ixeris enabled
  on Windows, and exits cleanly.
* **Contract**: 44 native Fabric API modules, each compared member-by-member with its upstream
  jar.

## Limits

* Alpha. Verified against **one** mod pack so far; runs are minutes long (60-180 s dwell), not
  hours of gameplay.
* Windows + JDK 25 only were tested. No installer: building from source is required.
* In `toolkit/`, the method `Surgery` feature is not functional in game (its live proof
  failed). `faststartup/` ended as a negative result.
* There is no documentation beyond this README, by choice.

## 作者的话 / From the author

1. 除去该项目内的NEOFORGE、FABRIC以及误包含的他人整合包、模组、逆编译分析数据，所有编写的代码均由我本人AZZRCN（个人主页：<https://space.bilibili.com/620657947>）和DEEPSEEK模型协作完成，请尊重我的成果，请不要抄袭。
2. 自该项目上传到GITHUB后，若在之后的日子里，你较大量使用了我的代码并以此谋取金钱利益、声望利益（如果你名声大振，而且没有在传播信息内附带该项目信息，以及致谢信息的话），我将保留对你的道德谴责的权利。
3. 欢迎各位加入该项目的贡献。欢迎提交ISSUE。该项目大约每两月提交一次推送。
4. 感谢NEOFORGE、FABRIC团队，以及FORGE团队，感谢它们得以让我们玩上如此丰富多彩的Minecraft世界，以及社区，并且贡献出了如此众多的模组开发者，以及狂热热潮。若评论的话，我认为现代销量超过20%来自模组玩法。
5. 以及感谢Ray-T，正是他的代码使我发愤图强，因为我知道AI不是如此用的。作为一位CSP参与者，我也经历过手写代码的时代，我也见过AI的变迁，我也写过自己的oi.hpp（OJ网站板子文件）。我深知AI能干什么，不能干什么，在中国大陆还没有大规模普及claude以及openai的模型之前，我们都还得保留一份如何使用AI的判断。因此，我不打算提交任何除了readme之外的document，以防Ray-T一股脑把它们交给AI，我也不希望我被蒸馏。

### 附注（GLM 建议）

如果你想做贡献的话，不妨也用AI来阅读本项目。两周后我将检查信箱(qazwsx233343@163.com），若有document需要的话，我可以传输给您。

我深知这个项目虽然避免了幻想编程，但还没有避免AI编程的顽疾：“臃肿”。它的体量已经达到难以想象了，我不太希望您手动研读代码。实话实说，我对JAVA编程的了解也颇为浅薄，但是我知道根据我的过往经验判断它是不是一个“还不错”的项目。例如，该项目中所涉及的自动推断。

（`AUTHORS` / `NOTICE` 中的 79257161862、QAZWSX233343、AZZR 均为作者本人，即 AZZRCN。）

## License and third-party notices

Forbric is licensed under the Apache License, Version 2.0 (see `LICENSE`). Third-party
components it is built against or derived from -- NeoForge, Fabric API, Forge and others --
are acknowledged in `NOTICE` (see also `LICENSE-fabric-api`).
