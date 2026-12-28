# Third-party material

- **TinyASR** (library and speech models), GPL-3.0-or-later: recognizes speech on the phone. The library is built from
  source by `tools/build_tinyasr.sh` and linked into the APK, so an APK that contains it is, as a whole, under the
  GPL v3; this repository's own source files stay MIT. The models are downloaded by the app when the user asks.
  https://github.com/dkaraush/tinyasr
- **Silero VAD**, MIT License: tells speech from silence for TinyASR; downloaded with its models.
  https://github.com/snakers4/silero-vad

- **Material Symbols** (Rounded), Google, Apache License 2.0: icons in `app/src/main/res/drawable/ic_*.xml`.
  https://github.com/google/material-design-icons
- **Dictionaries**: Leipzig Corpora Collection word lists (CC BY 4.0), prepared by HeliBoard's aosp-dictionaries
  (`wordlists_experimental/main_en_US.combined`, `main_ar.combined`, `main_de.combined`). Built into `en.dict` /
  `ar.dict` / `de.dict` by `:engine:buildDicts`.
  https://wortschatz.uni-leipzig.de/en/download/ · https://codeberg.org/Helium314/aosp-dictionaries
- **Unicode emoji data**: `emoji-test.txt` (Emoji 15.1) and the CLDR 44 emoji annotations
  (`common/annotations/{en,ar}.xml`, `common/annotationsDerived/{en,ar}.xml`), © Unicode, Inc., Unicode License v3.
  Fetched by `tools/fetch_emoji.sh` and built into `emoji.txt` and `emoji-words-{en,ar}.txt` by `:engine:buildEmoji`.
  https://www.unicode.org/license.txt · https://unicode.org/Public/emoji/15.1/ · https://github.com/unicode-org/cldr
