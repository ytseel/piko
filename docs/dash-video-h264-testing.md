# DASH video → H.264

In Instagram's Piko Settings → Downloads, enable **Prefer DASH format**, **Convert DASH audio to AAC**, and **Convert DASH video to H.264**. The new toggle is off by default. It uses the device's platform AVC encoder and decoder, not a downloaded FFmpeg binary. Existing AVC tracks are copied without a second encode. SDR non-AVC video is converted at the original coded resolution and timestamps. HDR, missing codecs, invalid output, or conversion errors keep the original and show a warning.

## Device acceptance checklist (not yet run)

Use your own or authorized media.

- 1080×1920 AV1 + separate xHE-AAC at 30 fps: inspect the output for AVC and AAC-LC, original resolution, complete duration and synchronized audio; import in CapCut.
- Repeat at 60 fps and with landscape and rotated video; check the opening and ending frames and orientation.
- AVC DASH + audio: no unnecessary video encode. With video conversion off, compare output with the upstream behavior.
- Silent AV1 and combined video/audio sources: retain silence or the original embedded audio as applicable.
- Unsupported codec/HDR: see the failure warning, save the original, and confirm no leaked temporary file or duplicate tracks.
- Try several clips in a batch, and with both metadata settings; confirm subsequent downloads and photos are unaffected.
- Check logs for conversion failures and verify the phone remains responsive during encoding.
- Example local inspection: `ffprobe -v error -show_streams -show_format file.mp4`. AVC is listed as h264, AAC-LC as aac with LC profile.

Conversion is best effort, not a guarantee of compatibility with every hardware encoder or editing application. The AAC conversion setting applies to Piko's existing separate DASH audio conversion path.

## Build and install the test bundle

Run the existing **Test pull request** workflow for this branch (Java/Gradle/Android build). After a successful run, download the `patches-bundle` artifact and extract its `.mpp` file. Import it as a local patch bundle in a compatible Morphe Manager version, then patch a supported Instagram APK with **Download media** selected. Keep your working patched APK and settings backup. This is a test build, not a published release; verify the acceptance checklist before making it your main patch source.
