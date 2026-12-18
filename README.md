# FotLab

FotLab is an Android APP for digital photography post-processing. It helps user to apply cinematic LUTs
onto RAW images. FotLab has an embedded PTP/IP client that can be used to connect to PTP/IP-compatible cameras.

## Disclaimer

This software is provided "as is", without warranty of any kind, express or implied,
including but not limited to the warranties of merchantability, fitness for a particular
purpose and noninfringement. In no event shall the authors or copyright holders be liable
for any claim, damages or other liability, whether in an action of contract, tort or
otherwise, arising from, out of or in connection with the software or the use or other
dealings in the software. You use this software entirely at your own risk and responsibility.
No guarantee is given that the software will meet your specific requirements, operate
uninterrupted, or be error-free.

## Supported devices

Can transfer RAW image from all PTP/IP compatible cameras with WiFi, e.g. Canon, Nikon, etc.

For PMCA-RE supported old Sony cameras, carefully install [PMCA-iPTP](https://github.com/fot-lab/fotlab/releases/tag/pmca-iptp-2026.12.09.23.19-rc) (no warranty) with [PMCA-RE](https://github.com/ma1co/Sony-PMCA-RE/releases/tag/v0.18) to arm the camera with PTP/IP support.

> **Warning:** Not all Sony cameras support PMCA-RE or PMCA-iPTP. Some newer Sony cameras may already have built-in PTP/IP support. Using these tools or installing custom software may permanently damage or render your camera unusable. Evaluate carefully before proceeding. This project provides no guarantees whatsoever, and you assume all risks and consequences of any loss or damage.

# Manual
[Wiki](../../wiki)

Latest stable release: [FotLab Build](../../releases/tag/v2026.12.09.23.17)

## Credits

This project has been inspired by many awesome projects, including:
- [RawTherapee](https://github.com/RawTherapee/RawTherapee)
- [DNGLab](https://github.com/dnglab/dnglab)
- [rawloader](https://github.com/pedrocr/rawloader)
- [LibRaw](https://github.com/LibRaw/LibRaw)
- [RawDB](https://rawdb.dnglab.org/)
- [Raw-Alchemy](https://github.com/shenmintao/Raw-Alchemy)
- [RawAlchemyCpp](https://github.com/GoldJohnKing/RawAlchemyCpp)
- [RapidRAW](https://github.com/CyberTimon/RapidRAW)
- [exiftool](https://exiftool.org/)
- [purple-fringe](https://github.com/mjambon/purple-fringe)
- [docker-android](https://github.com/HQarroum/docker-android)
- [alpine-android](https://github.com/alvr/alpine-android)

## License

The original code of this project is licensed under the GNU General Public License v3.0 (GPL-3.0). See [LICENSE.md](LICENSE.md) for the full notice.

Third-party modules under `external/` (git submodules) are independent external projects, each governed by its own license. This project claims no rights over them and provides no warranty of any kind regarding the accuracy, completeness, or applicability of their license terms. When using, modifying, or redistributing those modules, refer to the license of each individual module.

## Features
- [x] RAW image decoding to linear space (from dnglab/rawler)
- [ ] JPEG/PNG/HEIC image decoding to linear space
- [x] Working space D50 ProPhoto (dnglab/rawler/RawAlchemyCpp)
- [ ] Camera profile decoding + correction
- [ ] Lens profile decoding + correction
- [x] Exposure adjustment
- [x] Highlight compression
- [x] Defringe-correction for transitional chromatic aberration
- [x] Defringe-correction for axial chromatic aberration purple/magenta (heuristic model with 0.00000001 B parameters from purple-fringe)
- [x] Defringe-correction for axial chromatic aberration green/cyan (inspired by purple-fringe)
- [ ] Crop and rotate
- [x] White balance adjustment
- [x] Demosaic alogrithm (from RawTherapee)
- [x] Denoise alogrithm (implemented)
- [ ] Dehaze alogrithm 
- [x] Applying gamma/LOG curves (implemented by RawAlchemyCpp)
- [x] Applying LUT filters (implemented by from RawAlchemyCpp)
- [x] Image export
- [x] Generic PTP/IP Image Transfer Support JPEG/RAW over WiFi
- [x] Camera with SONY NEX WiFi DLNA Share Support JPEG

