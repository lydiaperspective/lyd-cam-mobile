# On-device validation
- Pixel 10: grant camera permission, refresh source list; record all visible IDs and focal lengths. Select each directly advertised front/rear Camera2 device. Compare the list to CameraManager.cameraIdList; no extra child physical lens IDs should be listed. Verify a saved old physical lens falls back to its parent. Compare supported sizes and actual resulting JPEG dimensions.
- Rotate portrait/landscape while previewing and verify preview and saved orientation.
- Test normal and night photos in bright and low light. Verify vendor night extension vs. four-frame fallback status, quality, capture delay, and failure recovery.
- Record 1080p/30, and each available 60fps/4K option, with and without mic permission. Confirm resulting MP4 dimensions, frame rate, audio, video playback and short-recording behavior.
- Connect UVC webcam or capture card over OTG. Grant USB permission; try each MJPEG/YUYV option and fps, disconnect/reconnect, switch to a phone camera and back, capture photos/videos. For non-UVC devices verify clear unsupported behavior.
- Use a spare SD card with CR2+JPEG pairs, PNG, MOV and files spanning months/years. Check EXIF and fallback dates, unique names, byte verification, filtering, and gallery previews. Check that canceling deletion leaves all originals intact. Remove card mid-import: verify no failed files offered for deletion. Change a source after successful import: deletion must refuse it.
- Check gallery rename/create/move/delete with cancel and confirmation. Test biometric, device PIN, and password unlock, wrong credentials, timeout, closing, backgrounding and process restart. External copies must not be treated as encrypted.
- Pick a writable output folder; verify new camera originals and output copies; revoke permission and confirm a failed copy message without losing the internal original.
- Import preview: all recognized card files selected initially; verify JPEG/PNG, CR2 and MOV thumbnails or format placeholders, select none/all, toggle types and individual files, and long-press preview.
- Import the same set twice: duplicate prompt must distinguish identical content even if renamed; files with identical names but different content must be treated as new. Choose Skip (no new duplicates, no SD removal eligibility), then Overwrite (preserve original asset IDs/gallery paths and verify bytes; locked duplicates must not be overwritten without access). Test duplicates from within one scan and source changed between preflight and copy.
- Photo/video focus: on an AF-capable lens, switch between AF and MF, slide to far/near and check optical sharpness changes (including during video recording). In AF tap near each corner and center, check that the visible focus indicator and actual object sharpness correspond after rotation/cropping/mirroring. Tap again to refocus, press AF to resume continuous AF. Verify fixed focus sensors hide unsupported modes. USB global AF/MF should only appear when the UVC camera reports those controls; USB spatial AF regions are not provided by the current UVC library.
- Flash: starts Off; select Automatic in bright and dark scenes and verify still flash is metered rather than forced. Always on keeps the LED illuminated during preview, photo capture and recording; switch back off or leave the camera and check that LED turns off. Video Auto should enable torch for low-light recording only, and hold the chosen state until recording ends or the user changes the setting. No flash control should appear on unsupported cameras or Night mode.


### Viewfinder geometry (v0.1.3)
- In portrait, select each directly exposed rear/front Camera2 camera. Point
  at text or a rectangular screen. Check that the text is upright, the aspect
  ratio is undistorted, and all four edges of the selected stream are visible
  (black bars are expected when its aspect differs from the display).
- Rotate to both landscape orientations and back to portrait, then rotate
  180 degrees if the phone allows it. Confirm the preview remains upright.
- Enable Fill viewfinder from capture options; confirm it uniformly crops the
  preview rather than stretching it. Disable to recover the full frame.
- Tap a near-side subject and check focus aligns with its visible position,
  including mirrored front-camera preview. Taps in black bars must do nothing.
- Capture photos and video in portrait and landscape; verify saved media is
  upright and has the requested dimensions. The preview mirroring/fit setting
  should not change original files. Check Night (native and fallback).
- Connect a supported UVC camera and test different stream aspect ratios. Its
  feed should stay upright and keep its proportions as the phone rotates.

### Pinch zoom (v0.1.5)
- In Photo mode pinch out/in on every directly exposed camera, including AF, MF and fixed-focus cameras. Verify the multiplier badge and advertised minimum/maximum; supported logical cameras may use ultrawide/telephoto automatically. Tap the badge to reset to normal zoom.
- Capture at multiple zoom settings and compare the saved JPEG field of view to the preview. Repeat in video including zoom changes while recording, then verify the MP4. Changing flash, focus, or recording state must not reset zoom.
- Tap to focus after zooming and after rotating/mirroring. A two-finger gesture or drag must not trigger AF when the last finger is lifted. Confirm focus in the legacy cropped region.
- Check Night mode: native extension zoom only when the extension advertises its request key, fallback Night uses Camera2 zoom. No changes while a still capture/stack is in progress.
- For supported UVC hardware with absolute zoom, check the actual preview and original JPEG/MP4 change together and the badge reflects hardware steps. Unsupported webcams must not offer preview-only cropping.

### Gallery photo viewer (v0.1.6)
- Open a middle photo from a gallery with mixed JPEG, RAW and video items. Swipe in both directions; the image, title, counter and file metadata must agree and preserve grid order, skipping videos. The first/last page cannot go beyond the gallery. Repeat with Images and RAW filters.
- Pinch around an off-center subject, pan while zoomed, and verify the image cannot be dragged past its actual edges. An image smaller than the viewport on one axis remains centered on that axis. Pinch back to fit or tap Fit; releasing the remaining finger after pinching must not swipe.
- Rotate while zoomed and confirm the image remains bounded. Previous/next arrows must work while zoomed, resetting each new page to fit. Move/Delete must refer to the current photo, not the initially opened one, and remain disabled during a page transition.
- Browse large images and remote-only Immich previews repeatedly; no stale image should appear on a new page. RAW preview unavailable placeholders and retry should continue to work. Confirm a video still opens in its separate player. Timed gallery locks must close the viewer and stop displaying any pages when authorization expires.
