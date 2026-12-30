# On-device validation
- Pixel 10: grant camera permission, refresh source list; record all visible IDs and focal lengths. Select each advertised front/rear physical camera and confirm distinct images. Compare supported sizes and actual resulting JPEG dimensions.
- Rotate portrait/landscape while previewing and verify preview and saved orientation.
- Test normal and night photos in bright and low light. Verify vendor night extension vs. four-frame fallback status, quality, capture delay, and failure recovery.
- Record 1080p/30, and each available 60fps/4K option, with and without mic permission. Confirm resulting MP4 dimensions, frame rate, audio, video playback and short-recording behavior.
- Connect UVC webcam or capture card over OTG. Grant USB permission; try each MJPEG/YUYV option and fps, disconnect/reconnect, switch to a phone camera and back, capture photos/videos. For non-UVC devices verify clear unsupported behavior.
- Use a spare SD card with CR2+JPEG pairs, PNG, MOV and files spanning months/years. Check EXIF and fallback dates, unique names, byte verification, filtering, and gallery previews. Check that canceling deletion leaves all originals intact. Remove card mid-import: verify no failed files offered for deletion. Change a source after successful import: deletion must refuse it.
- Check gallery rename/create/move/delete with cancel and confirmation. Test biometric, device PIN, and password unlock, wrong credentials, timeout, closing, backgrounding and process restart. External copies must not be treated as encrypted.
- Pick a writable output folder; verify new camera originals and output copies; revoke permission and confirm a failed copy message without losing the internal original.
