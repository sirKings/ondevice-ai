# Source information for the supplied native runtimes

The package retains the original LiteRT-LM and ONNX Runtime licenses and complete
supplied third-party notices under `Native/`. These binaries are redistributed
unchanged. Their upstream release source and Eigen source locations are listed
below so recipients can obtain the source referenced by those releases without
an SDK checkout or charge from this project.

## LiteRT-LM 0.20.0

- [Release source at the pinned commit](https://github.com/google-ai-edge/LiteRT-LM/tree/95df4c2a932b4917ace66fcfef6c154e8d2a6699).
- [TensorFlow dependency declaration](https://github.com/google-ai-edge/LiteRT-LM/blob/95df4c2a932b4917ace66fcfef6c154e8d2a6699/WORKSPACE)
  and [supplied TensorFlow patch](https://github.com/google-ai-edge/LiteRT-LM/blob/95df4c2a932b4917ace66fcfef6c154e8d2a6699/third_party/tensorflow/tensorflow.patch).
- The pinned TensorFlow source's [Eigen recipe](https://github.com/tensorflow/tensorflow/blob/faa06da43657488c1f7479289d11d15e03a15ba1/third_party/xla/third_party/eigen3/workspace.bzl)
  identifies Eigen revision `ea13a98decd497a8c5588fb5de71b57bcf10d864`.
- [Download that Eigen source archive](https://gitlab.com/libeigen/eigen/-/archive/ea13a98decd497a8c5588fb5de71b57bcf10d864/eigen-ea13a98decd497a8c5588fb5de71b57bcf10d864.tar.gz).
  Its SHA-256 is `35c6126e246585d9cf6600b65471582c2701aae64b784a6fd19168a90cfc841e`.
  The source archive includes `COPYING.MPL2` and the upstream source license notices.

## ONNX Runtime 1.24.3

- [Release source at the pinned commit](https://github.com/microsoft/onnxruntime/tree/3a728b75062256951b6e19ce718907cf1a1d4cf0).
- Its [dependency recipe](https://github.com/microsoft/onnxruntime/blob/3a728b75062256951b6e19ce718907cf1a1d4cf0/cmake/deps.txt)
  identifies Eigen revision `1d8b82b0740839c0de7f1242a3585e3390ff5f33`.
- [Download that Eigen source archive](https://github.com/eigen-mirror/eigen/archive/1d8b82b0740839c0de7f1242a3585e3390ff5f33/eigen-1d8b82b0740839c0de7f1242a3585e3390ff5f33.zip).
  The upstream recipe's SHA-1 is `05b19b49e6fbb91246be711d801160528c135e34`;
  the downloaded archive's SHA-256 is
  `6a60d76351f97132669daeeb721d6bf14b008101883ad2d687a3201c5c461eb0`.
  The source archive includes `COPYING.MPL2` and the upstream source license notices.

## Scope

Both immutable Eigen archives were publicly downloadable on 10 December 2026
and matched the digests in the release source recipes. The original vendor
notice bundles remain authoritative upstream notice inputs and are retained
without removing unfamiliar sections. MPL-covered source remains available
under its applicable source license; the project's Apache-2.0 license does not
replace those terms.

These references describe upstream release recipes and available source. They
are not an independent reconstruction of either vendor binary, an assertion
about every linked file or build flag, or a conclusion that every component
mentioned in an omnibus vendor notice is linked into every iOS slice. No native
binary modification, model download or inference is performed by this notice.
