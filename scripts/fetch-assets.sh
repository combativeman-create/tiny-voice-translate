#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Downloads the official tinyasr + tinytranslate WebAssembly engines and the
# Persian + English model files into app/src/main/assets/www/.
#
# Every URL is pinned to an exact commit of the upstream repository and every
# file is verified with its SHA-256 checksum, so the GitHub Actions build is
# reproducible and cannot silently pick up a changed file.
# ---------------------------------------------------------------------------
set -euo pipefail

ASR_COMMIT="c2e03f26442ab2e4b9e14c3919a85eede2f86d84"   # dkaraush/tinyasr  (2026-12-29)
TR_COMMIT="7a5531ca12c0712394664dd7dc9f94d888c9a6c5"    # dkaraush/tinytranslate (2026-12-29)

ASR_RAW="https://raw.githubusercontent.com/dkaraush/tinyasr/${ASR_COMMIT}"
TR_RAW="https://raw.githubusercontent.com/dkaraush/tinytranslate/${TR_COMMIT}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WWW="${ROOT}/app/src/main/assets/www"

fetch() {
  local url="$1" dest="$2" sha="$3"
  mkdir -p "$(dirname "$dest")"
  if [ -f "$dest" ] && echo "${sha}  ${dest}" | sha256sum -c --status 2>/dev/null; then
    echo "already OK: ${dest}"
    return 0
  fi
  echo "downloading ${dest}"
  curl -fsSL --retry 5 --retry-delay 3 --retry-all-errors --connect-timeout 30 -o "${dest}.part" "$url"
  if ! echo "${sha}  ${dest}.part" | sha256sum -c --status; then
    echo "CHECKSUM MISMATCH for ${dest}" >&2
    rm -f "${dest}.part"
    exit 1
  fi
  mv "${dest}.part" "${dest}"
  echo "OK ${dest} ($(stat -c%s "${dest}") bytes)"
}

# ---- tinyasr engine (WebAssembly, includes tinylid language ID) ----
fetch "${ASR_RAW}/web/tinyasr.wasm"             "${WWW}/asr/tinyasr.wasm"             "feaf674f85b66ff80243397f3c10f103d5eef92ffae277490601ea45af2eb0e7"
fetch "${ASR_RAW}/web/tinyasr-relaxed.wasm"     "${WWW}/asr/tinyasr-relaxed.wasm"     "02f5b68c069a71596817992adfdfeb1657e979b39fdb9463c48ecbef7acf1e1d"
fetch "${ASR_RAW}/web/tinyasr-mt.wasm"          "${WWW}/asr/tinyasr-mt.wasm"          "80207fee72bef4b7302531f47707c33529e33c2d49f2e6cb9b9f227e8c91676e"
fetch "${ASR_RAW}/web/tinyasr-mt-relaxed.wasm"  "${WWW}/asr/tinyasr-mt-relaxed.wasm"  "a129bb4e1eb5beabd3bdf544fc0491c7d3231d2f01aad5d1273eeb960dc4923f"

# ---- tinyasr models: Persian v2 (fa.tzf) + English (en-ru-uk.tzf) + VAD / LID / paragraph ----
fetch "${ASR_RAW}/models/fa.tzf.gz"             "${WWW}/models/fa.tzf.gz"             "aaec798b1752cac92070a21f76ade1eb5773d118990345006f92891978a81514"
fetch "${ASR_RAW}/models/en-ru-uk.tzf.gz"       "${WWW}/models/en-ru-uk.tzf.gz"       "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"
fetch "${ASR_RAW}/models/silero_vad.onnx.gz"    "${WWW}/models/silero_vad.onnx.gz"    "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"
fetch "${ASR_RAW}/models/tinylid.bin.gz"        "${WWW}/models/tinylid.bin.gz"        "3c5a84e8ef21c8245f07a9fe1f3ea2c0bf1366b2a2db7ecc26668d491ecf8e79"
fetch "${ASR_RAW}/models/tinypar.tpar.gz"       "${WWW}/models/tinypar.tpar.gz"       "e8b35212b43fd673de7fd86ced813fe44a2b126132a52b1c394d227e04917f4c"

# ---- tinytranslate engine (WebAssembly: relaxed / simd / scalar, each single + multi-thread) ----
fetch "${TR_RAW}/web/tinytranslate.wasm"            "${WWW}/translate/tinytranslate.wasm"            "5a2e29b465efa84a70d56aac423413a29eae94b0792b2686c248ba5b80af645b"
fetch "${TR_RAW}/web/tinytranslate-relaxed.wasm"    "${WWW}/translate/tinytranslate-relaxed.wasm"    "c4cf7c79b6f830d6f15cfee9dae67354aed8146b2f688dd198d19f505a23c566"
fetch "${TR_RAW}/web/tinytranslate-scalar.wasm"     "${WWW}/translate/tinytranslate-scalar.wasm"     "edc9b3c8c5455000eca1e0b358c47c80126ef036eb18aa52fdb734df96e609a1"
fetch "${TR_RAW}/web/tinytranslate-mt.wasm"         "${WWW}/translate/tinytranslate-mt.wasm"         "3cbe6597b29e69a1664fbaee6bd93e423f2b889da415f5dd38ce45bae50b5c0d"
fetch "${TR_RAW}/web/tinytranslate-mt-relaxed.wasm" "${WWW}/translate/tinytranslate-mt-relaxed.wasm" "8164399a415d69a4a72b457e0f42329dd536d633cd59e0a050c0fd305b6a4081"
fetch "${TR_RAW}/web/tinytranslate-mt-scalar.wasm"  "${WWW}/translate/tinytranslate-mt-scalar.wasm"  "f2f63eb55257f8685ba8c5ebd0fa687ec1c9bbdf750a540606e56ee9ac231f7f"

# ---- tinytranslate models: core + English + Persian packs ----
fetch "${TR_RAW}/models/core.ttpack.gz"         "${WWW}/models/core.ttpack.gz"         "3c018c6c600e34404f85a8b31a82ffb93d2373e8672c84a063d5e667d8221d07"
fetch "${TR_RAW}/models/en.ttpack.gz"           "${WWW}/models/en.ttpack.gz"           "86a555b72fd433fd9e113449ac5d7ba07de886238d8c4177b2783f7f8fbda34b"
fetch "${TR_RAW}/models/en_in.ttpack.gz"        "${WWW}/models/en_in.ttpack.gz"        "3fa24794a4f2da8e5e7b62ca816a629f4e8b86a402beae0d3a28f9256f1761f7"
fetch "${TR_RAW}/models/en_out.ttpack.gz"       "${WWW}/models/en_out.ttpack.gz"       "ef7520183495692863a3308e9a60d87630ba10479b420b2e8e224f07fa6fc9a2"
fetch "${TR_RAW}/models/fa.ttpack.gz"           "${WWW}/models/fa.ttpack.gz"           "4e54fa25064250fa130e72dd50092dc7fd685c1a941d633e08ba73c29dac1806"
fetch "${TR_RAW}/models/fa_in.ttpack.gz"        "${WWW}/models/fa_in.ttpack.gz"        "7ada47eaf618a31552e59e5da13bacd062d81ac8d7248aad0fb1d2b242bdfdbc"
fetch "${TR_RAW}/models/fa_out.ttpack.gz"       "${WWW}/models/fa_out.ttpack.gz"       "342e7459ba4874ecfcc1be6ae39996a9db6c68c2f37cde3c962f463d2a6dd28e"

echo
echo "All engine and model files are in: ${WWW}"
du -sh "${WWW}/asr" "${WWW}/translate" "${WWW}/models"
