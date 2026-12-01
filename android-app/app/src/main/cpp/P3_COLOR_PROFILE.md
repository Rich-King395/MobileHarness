# Display P3 color profile

`display_p3_icc.h` contains a project-authored, compile-time ICC matrix/TRC profile. It describes public Display P3 colorimetry, contains no image/user data, and is covered by the project's Apache-2.0 license. No profile binary is copied from a phone or from a third-party distribution.

The layout follows the [ICC matrix/TRC display profile format](https://www.color.org/specification/ICC.1-2022-05.pdf): ICC 4.3, RGB input, XYZ D50 PCS, nine tags, one shared function-4 parametric curve for the three channels. `rXYZ/gXYZ/bXYZ` contain D50-adapted Display P3 primaries; the transfer function is sRGB, **not** the cinema DCI-P3 transfer/white point. The serialized object is 536 bytes. Description, copyright field and creation date are fixed public strings/constants, not runtime values.

Color parameter and serialization references:

- [Skia public named gamut and transfer definitions](https://api.skia.org/SkColorSpace_8h_source.html).
- [Pinned Skia ICC writer, commit 809c30246c803bb7b8d24bd1705f9ac8d18ec0bc](https://skia.googlesource.com/skia/+/809c30246c803bb7b8d24bd1705f9ac8d18ec0bc/src/core/SkICC.cpp), consulted for 16.16 rounding and profile structure; its implementation is not vendored or linked.
- [Pinned Android 13 r1 ColorSpace implementation](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/graphics/java/android/graphics/ColorSpace.java), including named primaries, white points and Bradford adaptation before creating a native color space. Downloaded public Java source SHA-256: `9913a8dc8362029124d11ce8661a321a3f83eb906bf7aef09421cfd1cb659b3e`.
- [PNG iCCP contract](https://www.w3.org/TR/png-3/#11iCCP). The P3 path writes `iCCP` and no conflicting `sRGB` declaration.

The frozen header parameters use the **Android 13 named Display P3 native-color-space adaptation**, not the slightly different generic Skia Display P3 approximation. An initial development header used the latter; the synthetic system probe found five entries that differed by one or two units of 16.16. The correction is explicit here and in the new source freeze. No pixel correction or oracle tolerance was introduced.

The actual system probe's tag-column order `[rX,rY,rZ,gX,gY,gZ,bX,bY,bZ]` is `[33757,15806,-69,19135,45367,2745,10299,4363,51403]`. Type-4 transfer coefficients in `g,a,b,c,d,e,f` order are `[157286,62119,3417,5072,2651,0,0]`, shared by all channels. Header `kP3MatrixD50` stores that same matrix in row-major order. These public standard parameters are **not** panel characterization, device calibration, image content or user data.

The values were independently reproduced with the pinned Java numerical methods: named P3 primaries `(0.680,0.320),(0.265,0.690),(0.150,0.060)`; D65 xy `(0.31271,0.32902)`; D50 xy `(0.34567,0.35850)`; `computeXYZMatrix`, `xyYToXyz`, `chromaticAdaptation(BRADFORD,...)`, then `mul3x3(adaptation,sourceMatrix)`. Preserving Java float arithmetic gives the tag columns `[0.51509726,0.24117948,-0.0010490874,0.29196975,0.6922441,0.04188308,0.15714493,0.066576496,0.7843544]`. Rounding each with `floor(double(value)*65536+0.5)` exactly reproduces all nine system-probe integers. The transfer coefficients are the same rounding of `(2.4,1/1.055,0.055/1.055,1/12.92,0.04045,0,0)`.

Profile-description/copyright strings and header date differ from a system-generated profile but do not alter these colorimetric parameters. This match is not a claim that all phones emit identical ICC binaries. Strict synthetic source/raw samples, ICC metadata, same-decoder A/B and real screenshot cancellation checks are still required before admission; new devices/OS implementations require their own compatibility verification. Nothing in the candidate silently converts gamut to accommodate a different profile.

Encoding only reads the original strided opaque RGBA8 pixels. It neither converts gamut nor runs the system encoder to obtain profile data. Existing filters, compression level, cancel-safe output, native allocation clearing and Bitmap lock ownership remain in place. Unknown color-encoding codes return `UNSUPPORTED` before writing output; cancellation/error never triggers a second encoding.
