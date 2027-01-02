# MelonLoader FEX/ARM64EC sequential interop patch

Super Auto Pets (Steam AppID 1714040) runs x86-64 Windows .NET under Wine/FEX on
ARM64EC. MelonLoader 0.7.5 sets `GeneratorOptions.Parallel = true` in
`Dependencies/Il2CppAssemblyGenerator/Packages/Il2CppInterop.cs`, so
Il2CppInterop's `Pass90WriteToDisk` writes generated assemblies with
`Parallel.ForEach`. That starts a worker thread per CPU at once, which can
deadlock in FEX thread creation and stall MelonLoader at `Writing assemblies...`
with no error.

VoxDeck rebuilds MelonLoader's `Il2CppAssemblyGenerator.dll` from source with
`Parallel = false`, so `Pass90WriteToDisk` takes its existing sequential
`foreach` path and writes the generated assemblies one at a time.

## Upstream source

- Repository: <https://github.com/LavaGang/MelonLoader>
- Version: `v0.7.5`
- Commit: `6accb4e133bb6d06169b39148ac1e9c89f109ef6`
- Release asset: <https://github.com/LavaGang/MelonLoader/releases/download/v0.7.5/MelonLoader.x64.zip>
- Release asset SHA-256: `d9907a43f57b8301e5564273e06c143b2acff10df1dfa3722f07ef7ad628e9fc`
- Stock file in the release zip:
  `MelonLoader/Dependencies/Il2CppAssemblyGenerator/Il2CppAssemblyGenerator.dll`
- Stock file size: 49,152 bytes
- Stock file SHA-256: `6ae4d6519c1496db4d2108042f9c8d2265f5ff2cd3408a3e692b01303f56366b`

## Patch and shipped binary

- Patch: `patches/0001-write-interop-assemblies-sequentially.patch` (one line:
  `Parallel = true` to `Parallel = false` in
  `Dependencies/Il2CppAssemblyGenerator/Packages/Il2CppInterop.cs`).
- Shipped binary:
  `app/src/main/assets/voxdeck/melonloader/fex-sequential/Il2CppAssemblyGenerator.dll`
- Patched size: 49,152 bytes
- Patched SHA-256: `9652c951d1a4a659fd96ce0d37987927618fb8d9120205c7591f765d77c8c73c`
- Build: .NET SDK 10.0.405 with `ContinuousIntegrationBuild=true`; the build is
  deterministic and produces the same SHA-256 from a fresh checkout. `Version`
  is `0.7.5`, `ForceRID` is `win-x64`, `Platform` is `x64`, `Configuration` is
  `Release`.

`Il2CppAssemblyGenerator.dll` is the only replaced file. The stock
`MelonLoader/net6/Il2CppInterop.Generator.dll` is unchanged.

## When it is installed

The Super Auto Pets recipe has `fexSequentialInterop: true`. At recipe install
time, `AccessibilityModInstaller.installFexSequentialInterop` replaces
MelonLoader's DLL only when the container's Wine version contains `arm64ec`
(the FEX/ARM64EC path). Other containers and devices keep MelonLoader's stock
file untouched.

The installer:

1. Accepts the stock file only at 49,152 bytes with SHA-256
   `6ae4d6519c1496db4d2108042f9c8d2265f5ff2cd3408a3e692b01303f56366b`.
2. Verifies the bundled patched asset at 49,152 bytes with SHA-256
   `9652c951d1a4a659fd96ce0d37987927618fb8d9120205c7591f765d77c8c73c`.
3. Writes the patched file, then re-reads it and verifies the installed size and
   SHA-256 before logging `Installed FEX sequential Il2CppAssemblyGenerator.dll`.
4. Rejects an unrecognized MelonLoader DLL instead of overwriting a newer
   version; rebuild the patch for a new MelonLoader release if this happens.

Existing Super Auto Pets installs from an earlier APK need the recipe reinstalled
to apply the patch.

## Rebuild

Requires .NET SDK 10.x (tested with 10.0.405), `git` and `sha256sum`.

```sh
tools/melonloader/rebuild-il2cpp-assembly-generator.sh --stage
```

Options: `--verify-only` checks the staged asset against `binaries.sha256`
without building; `--work DIR` uses a fresh work directory; `--output FILE`
copies the built DLL to FILE; `--stage` copies it into the app assets;
`--allow-diff` reports a hash mismatch without failing.

## License

MelonLoader is Copyright 2020 - 2026 Lava Gang and licensed under the
Apache License 2.0. The modified DLL is redistributed under the same license;
the license text is in `app/src/main/assets/voxdeck/melonloader/LICENSE.md` and
the notice is in `app/src/main/assets/voxdeck/melonloader/NOTICE.txt`. The
patch is available in this directory, which is the corresponding source form of
the change.
