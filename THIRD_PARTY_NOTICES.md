# Third-party notices

LetsTv is distributed under the GNU General Public License, version 3. The complete licence text is
in [`LICENSE`](LICENSE).

## NextLib Media3 Extensions

- Project: <https://github.com/anilbeesetti/nextlib>
- Maven artifact: `io.github.anilbeesetti:nextlib-media3ext:1.11.1-0.19.0`
- Licence: GNU GPL v3
- Licence text: <https://github.com/anilbeesetti/nextlib/blob/main/LICENSE>

NextLib supplies the Media3 extension renderers used as software-decoder fallback. Platform MediaCodec
renderers remain preferred.

## Native codecs and subtitle dependencies

NextLib's published AAR embeds its native-dependency notices at
`assets/native-dependencies/`; those notices are packaged in the APK. They cover the bundled FFmpeg
build and its linked native components, including:

- FFmpeg 9.0.1, built with `--enable-version3` (LGPL v3)
- dav1d 1.5.4
- mbedTLS 3.6.7
- libass 0.17.5
- FreeType, Fontconfig, FriBidi, HarfBuzz, and libunibreak

Corresponding source is available from the upstream projects and the NextLib release used to build the
pinned Maven artifact. Local source changes in this repository are distributed with the LetsTv source
archive accompanying any binary release.
