# Pinned PNG dependencies

The candidate links these sources statically, without Android private PNG/Skia APIs:

| Library | Version | License |
| --- | --- | --- |
| [libpng](https://www.libpng.org/pub/png/libpng.html) | 1.6.59 | [libpng license](libpng/LICENSE) |
| [zlib](https://www.zlib.net/) | 1.4 | [zlib license](zlib/LICENSE) |

`manifest.json` records the official archive URLs, archive SHA-256 values and SHA-256 of every selected upstream file. These selected files are unmodified. Archives, executables, test images and upstream build products are not vendored. CMake uses explicit source lists; upstream example files are not compiled. `pnglibconf.h` is copied from the supplied prebuilt header into the build directory.

The wrapper uses RGBA8, no interlacing, filters NONE/SUB/UP and zlib level 3. Both local build types compile it with `-O2`; architecture-specific filter implementations are disabled for this first arm64 candidate. Library symbols remain private; only JNI entry points are exported. Each encode owns and clears its temporary memory. Normal system encoding remains the production default and does not load this library.

See the project performance plan and implementation record for eligibility, fallback, cancellation and equivalence contracts. Dependency upgrades require new hashes, native rebuilds and equivalence/cancellation regression; they must not silently change a frozen experiment.
