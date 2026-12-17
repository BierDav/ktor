# ktor client on the CLR (DotKt)

Builds ktor 3.6.2's client stack to .NET IL with [DotKt](https://github.com/tmyt/dotkt), following
the `tmyt/dotktx.compose` porting pattern: upstream common sources compiled unchanged from this
repository (`../ktor-*/common/src`) through `DotKt.Sdk.Mpp`, plus CLR actuals in `src/<Module>/clrMain`.

| Project | Assembly / package | Upstream | Status |
|---|---|---|---|
| `src/KotlinxIoBytestring` | `DotKtX.Kotlinx.Io.Bytestring` | kotlinx-io-bytestring 0.9.3 | see CI |
| `src/KotlinxIo` | `DotKtX.Kotlinx.Io` | kotlinx-io-core 0.9.3 (no `kotlinx.io.files`) | see CI |
| `src/KtorIo` | `DotKtX.Io.Ktor.Utils.Io` | ktor-io 3.6.2 | see CI |

kotlinx-io is not on the DotKt feed, so it is built here from upstream sources fetched by
`scripts/fetch-deps.sh` (tag 0.9.3).

Build: `clr/scripts/build.sh` (needs the .NET 10 SDK). CI: `.github/workflows/clr.yml`, which publishes
the packages to the rolling prerelease `ci-clr-dotkt` (versions end in `-bierdav.<run number>`).

Notes on DotKt limits found while porting: `docs/clr-notes.md`.
