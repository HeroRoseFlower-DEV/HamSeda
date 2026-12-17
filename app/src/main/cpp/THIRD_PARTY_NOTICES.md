# Third-party notices

## libopus 1.6.1

HamSeda builds and packages the official native Opus implementation from the
source archive published by the Xiph.Org Foundation:

- Release notes: https://opus-codec.org/release/stable/2026/01/14/libopus-1_6_1.html
- Source archive: https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz
- SHA-256: `6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1`

Copyright 2001-2023 Xiph.Org, Skype Limited, Octasic,
Jean-Marc Valin, Timothy B. Terriberry, CSIRO, Gregory Maxwell,
Mark Borgerding, Erik de Castro Lopo, Mozilla, Amazon.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

- Redistributions of source code must retain the above copyright notice,
  this list of conditions and the following disclaimer.
- Redistributions in binary form must reproduce the above copyright notice,
  this list of conditions and the following disclaimer in the documentation
  and/or other materials provided with the distribution.
- Neither the name of Internet Society, IETF or IETF Trust, nor the names of
  specific contributors, may be used to endorse or promote products derived
  from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.

Opus is subject to the royalty-free patent licenses specified at:

- Xiph.Org Foundation: https://datatracker.ietf.org/ipr/1524/
- Microsoft Corporation: https://datatracker.ietf.org/ipr/1914/
- Broadcom Corporation: https://datatracker.ietf.org/ipr/1526/

## Vazirmatn

- Project: https://github.com/rastikerdar/vazirmatn
- Google Fonts family metadata (version 16): https://fonts.google.com/specimen/Vazirmatn
- Upstream source release: https://github.com/rastikerdar/vazirmatn/releases/tag/v33.003
- Upstream SHA-256 manifest: https://tug.ctan.org/fonts/vazirmatn/manifest.json
- Regular TTF SHA-256: `b69fd4c680b8f3f225feabcc655a2c585d97627b8f5f5c0f9985e894069f3a56`
- Bold TTF SHA-256: `f635fdbea28f265de395ba83b4b1570dcf2f58d13c65469e61903b1c2d2ae723`
- Copyright 2015 The Vazirmatn Project Authors.
- License: SIL Open Font License 1.1; the full license is included in
  `app/src/main/assets/fonts/vazirmatn/OFL.txt`.

The app packages the regular and bold TTF files locally. The Gradle build
fetches the pinned Google Fonts v16 files, verifies each against the original
upstream SHA-256 value, and places them in generated Android font resources;
no network request for fonts is made at app runtime.
