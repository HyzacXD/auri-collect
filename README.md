<h1 align="center">Auri Collect</h1>

<p align="center">
  Records the same scene noisy and clean, to teach <a href="https://github.com/HyzacXD/auri-android">Auri</a> better noise reduction.<br>
  Android 10 or later · needs a camera with RAW · cannot go online
</p>

<p align="center"><b><a href="https://github.com/HyzacXD/auri-collect/releases/latest">Download the app</a></b></p>

Prop up your phone, tap once, wait. Even ten scenes are useful, and so is every different phone. Android asks once whether your browser may install apps.

## Three kinds of recording

Tap the label at the top of the picture to switch.

| | How many | What to do |
| :--- | :--- | :--- |
| **Tripod scene** | 10–20 | Put the phone on a tripod or lean it on something solid. Use the lens buttons, not pinch zoom. Tap the shutter, let go at once, and wait for "Saving, you can move the phone". |
| **Handheld** | 10 | Hold the phone as you always do, tap, and keep aiming until it says it's saving. This records how a hand shakes. |
| **Lens covered** | 1 for each lens you used | Lay the phone camera down on a table in a dark room, tap, and wait a few seconds. This records the sensor's own noise. |

## What to shoot

**Good:** rooms in the evening with normal lamps on, plus a few in brighter light · fabric, carpet, wood grain, book spines, food packaging, plants · dark corners and black objects · a new place or subject each time.

**Leave out:** anything that moves (people, pets, fans, curtains, leaves in the wind) · TVs and other screens, which flicker · faces, letters, documents, anything private · lamps shining straight into the lens.

## If the app says…

- **Something moved or the light changed:** the file is saved, but record the scene again.
- **The phone moves. Put it on something steady:** nothing was recorded. Find firmer support and don't touch the phone after tapping.
- **This lens or zoom gives no RAW:** tap another lens button. If every lens says so, this phone can't take part.
- **Still too bright: cover the lens completely:** try a darker room, or lay a cloth over the phone.

## Sending the files

They are in `Download/Auri Training`, roughly 100 MB for each scene. Keep at least 2 GB free while recording. Send the folder by cloud drive or USB cable to the person who asked you, then delete it. **Please don't attach recordings to issues here: everyone could see them.**

## Privacy

The app has no internet permission, so it cannot upload anything. The files contain pieces of what the camera saw, the phone model, the time and the camera settings, but no location and no name. The pictures are used to train Auri's noise reduction.

## For developers

This is Auri's own code with one build switch. Everything about recording is in [`training/`](app/src/main/java/com/auri/camera/training).

```
./gradlew :app:assembleRelease -Pauri.collector -Pauri.phoneOnly
python3 scripts/training_scene.py --preview "Auri Training"    # checks recordings, needs numpy and Pillow
```

A scene holds 8 clean frames at low ISO before and 8 after a burst of 12 noisy ones, plus up to 8 at higher ISO, all with the same amount of light. Of these it keeps four pieces of 1024 × 1024 pixels: the most detailed, the darkest and the plainest. The approach follows [DRIFT](https://arxiv.org/html/2604.03402v1) and [learning noise from dark frames](https://arxiv.org/abs/2310.09126v3).

Third-party parts: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
