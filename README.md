# FindIt

FindIt is an Android app that helps blind and low-vision people locate everyday belongings. Say **“Find my wallet”**, tap a quick-pick preset, or sweep a room. FindIt works both with a local computer vision server (YOLOE / YOLO-World / optional OpenAI or Ollama VLM) and **fully offline on-device** using a bundled quantized ONNX detector, speaking camera-aiming directions and showing a high-contrast bounding box overlay.

Directions describe how to **aim the camera**. FindIt estimates the object's position in an image. It provides no walking directions, measured distances or obstacle detection.

## Run it on an Android phone

You need Android 7 or later, a rear camera, a computer with Python 3.11–3.13, and Android [Platform-Tools](https://developer.android.com/tools/releases/platform-tools). No vision API key or paid inference service is required; FindIt analyzes camera frames locally on the computer. The first server setup needs internet access to install the model library and download its model and text encoder. After they are cached, detection runs locally. Android's speech recognition and English text-to-speech services must be installed and enabled to use the voice features. Typed search works without speech recognition.

### 1. Start the vision server

Extract the source ZIP, open a terminal in the extracted `FindIt` folder and run the commands for your operating system.

**macOS or Linux**

```sh
cd backend
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
cp .env.example .env
```

**Windows PowerShell**

```powershell
cd backend
py -3.12 -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
Copy-Item .env.example .env
```

Open `backend/.env` in a text editor. Leave `FINDIT_ACCESS_CODE` empty for USB setup, or set it to a random code for Wi-Fi access. `FINDIT_MODEL` defaults to `yoloe-11m-seg.pt` (local YOLOE open-vocabulary segmentation); `FINDIT_CONFIDENCE` adjusts the minimum detection confidence. FindIt does not need an API key—optionally set `OPENAI_API_KEY` (cloud) or `FINDIT_OLLAMA_MODEL` (local Ollama VLM) if you prefer a vision-language model. The first local start downloads and caches the model, so leave internet access enabled until the server reports that it is running.

Start the server with the command for your operating system and leave it running.

```sh
python -m uvicorn server:app --host 127.0.0.1 --port 8765
```

```powershell
.venv\Scripts\python.exe -m uvicorn server:app --host 127.0.0.1 --port 8765
```

### 2. Install the app and connect over USB

Enable **USB debugging** in the phone’s Developer options, connect it with a USB data cable, and accept the debugging prompt. In another terminal, change to the folder containing `FindIt.apk`. With Platform-Tools on your PATH, run:

```sh
adb devices
adb install -r FindIt.apk
adb reverse tcp:8765 tcp:8765
```

The phone should show as `device` in the first command. If your terminal can't find `adb`, run it from the Platform-Tools folder or add that folder to your PATH. The reverse tunnel makes the computer’s server appear at `http://127.0.0.1:8765` on the phone.

Open **FindIt → Settings → Check connection**. Use the default URL, leave the access code blank for USB or enter the configured code for Wi-Fi, then tap **Save**. A successful health check confirms that the phone can reach the computer and that the model finished loading.

### 3. Find something

1. Put a wallet or a set of keys on a clear surface under good lighting. Start with it toward the left or right of the camera view.
2. Tap **Voice command** and say **“Find my black wallet.”** Allow microphone and camera access when prompted. You can also type the object and tap **Start search**.
3. Hold the phone steady briefly in each direction. Listen for guidance about aiming, and for placement details when visible.
4. Tap **Voice command** again and say **“Find my keys”** to switch, **“Stop searching”** to stop, or **“Last seen black wallet”** to hear a saved sighting. The matching buttons work with TalkBack and typed text. Enable **Hands-free follow-ups** in Settings for short microphone windows during a search.
5. Tap **Stop search** when done. Turn the phone away from the object or dim the lights to try the “still searching” and image-quality paths. Tap **Last seen** for a saved target after restarting the app to check persistence.

### Connect without a USB cable

Use a computer and phone on the same trusted Private Wi-Fi network.

On Windows, run `.\backend\start_wifi.ps1` in PowerShell. It generates a random `FINDIT_ACCESS_CODE` if needed, opens Private-network Windows Firewall rules for FindIt, enables local Wi-Fi discovery, and prints the PC's URL(s) and access code. On the phone, open **FindIt → Settings → Find computer on Wi-Fi** (or type the printed `http://<ip>:8765` URL), enter the access code, tap **Check connection**, and tap **Save**.

On macOS/Linux (or manual setup), set `FINDIT_ACCESS_CODE` in `backend/.env` to a random code (for example from `python -c "import secrets; print(secrets.token_urlsafe(24))"`), set `FINDIT_ADVERTISE=1`, start Uvicorn with `--host 0.0.0.0`, allow inbound TCP port `8765` (and UDP `8766` for discovery) on the private-network firewall, and enter the computer’s local IPv4 URL and access code in Settings. The supplied debug APK accepts local HTTP for development. For remote use, put the backend behind HTTPS, set the access code, and enter its HTTPS URL in the app.

## How the code works

| File | What it does |
| --- | --- |
| `android/app/src/main/java/org/neocedrus/findit/MainActivity.java` | Wires controls, permissions, search/sweep/enrollment flows, auto-offline failover, adaptive scan cadence, smart zoom, and Settings. |
| `FindItView.java` | Builds the high-contrast native interface with quick-pick presets, zoom toggle, enrollment bar, mode badge, and `FIT_CENTER`-aligned low-vision bounding box overlay. |
| `CameraScanner.java` | Binds CameraX preview and silent `ImageAnalysis` frame sampling, applies frame rotation, manages CameraX zoom ratios, and resizes upright frames to at most 1,024 pixels. |
| `OfflineDetector.java` | Runs on-device quantized YOLOE (`findit_offline.onnx`) via ONNX Runtime Android for server-free detection, room sweeps, and visual-signature enrollment. |
| `OfflineVisionLogic.java` | Pure-Java preprocessing, letterbox coordinate mapping, NMS, HSV color matching, surface/landmark context, and visual-signature similarity. |
| `PhoneMotion.java` | Uses the gyroscope and game rotation vector to defer captures during fast motion, discard stale rotated frames, and signal panning for adaptive cadence. |
| `SpeechControls.java` | Starts Android speech recognition for one utterance at a time and uses the installed English TTS voice for guidance. |
| `Guidance.java` | Parses English voice commands (find, sweep, enroll, saved items, zoom, modes), maps image positions to directions, and computes smart zoom and adaptive scan cadence. |
| `VisionClient.java` | Handles `/health`, `/detect`, `/sweep`, `/enroll`, and `/enrolled` calls against the FastAPI server. |
| `ObservationStore.java` | Stores last-seen sightings, sighting history, quick-pick presets, and enrolled reference item metadata/signatures in local SQLite. |
| `backend/server.py` | Checks access and request size, verifies JPEGs, enhances dim lighting, and serves `/detect`, `/sweep`, `/enroll`, and `/enrolled` using local YOLOE/YOLO-World or optional OpenAI/Ollama VLMs. |
| `backend/start_wifi.ps1` | Windows helper that generates `FINDIT_ACCESS_CODE`, adds Private-LAN firewall rules, prints local URLs, and starts the Wi-Fi server with LAN discovery. |
| `backend/.env.example` | Documents the optional server access code. The actual `.env` stays out of source control. |
| `android/app/build.gradle` and `AndroidManifest.xml` | Define Android versions, CameraX dependencies, permissions and the app entry point. The debug manifest permits the documented local HTTP setup. |

### Search lifecycle

Start or voice command → CameraX preview → JPEG sample → POST /detect → YOLO-World object box → optional color check → direction → speech and vibration → next sample

**Search and sampling.** A request such as “Find my red wallet” becomes the description “red wallet.” The server removes recognized color words from the object prompt, asks YOLO-World for the object and common name variants, then checks for the requested color inside candidate boxes. A plain “wallet” search works too. After a response, the app schedules the next frame about 2.2 seconds later. There is only one scan request in flight for a session. Temporary failures delay retries up to 18 seconds. Stop, target changes and leaving the app invalidate the session, so an old result cannot update the new search. They also cancel queued samples and release the camera and microphone.

**Image processing.** The phone sends a JSON body containing target and a Base64 JPEG to the computer. The server decodes and downsizes the frame, rejects very dark images, and runs the local [Ultralytics YOLO-World model](https://docs.ultralytics.com/models/yolo-world) using the target as a text prompt. If a color appears in the target, it ranks detections by model confidence and the fraction of the box matching that color. It reports the center of the best bounding box as normalized coordinates. It returns found, not_found or unclear. Images stay on the computer and are not sent to an AI provider.

```json
{"status":"found","x":0.2,"y":0.8,"context":null}
```

**Direction and feedback.** The image origin is the upper-left corner. The middle band for each axis is 0.35 through 0.65. For the example above, X is left and Y is down, so FindIt says “Aim your phone slightly left and down.” When both coordinates are in the middle band, FindIt reports the center. A short vibration signals a new sighting and a double pulse signals centering. Repeated spoken messages are spaced out. Low lighting, loss of connectivity and unreadable frames have their own feedback.

**Voice and accessibility.** Tap **Voice command**, wait for **Listening**, then say an item name or a command such as “Find my keys,” “Stop searching,” “Last seen keys,” or “Repeat guidance.” Tap **Cancel voice command** to close the microphone. FindIt tries on-device English recognition on supported phones and can use Android’s default speech service when on-device recognition is unavailable. **Hands-free follow-ups** opens brief listening windows during a search and requires an explicit command such as “Find my keys.”

The camera panel opens when you start a search. The **Search status** card shows camera directions and offers **Read status aloud** when an English text-to-speech voice is available. FindIt follows Android’s light and dark themes and supports larger system text, keyboard focus, and labeled controls for TalkBack and Switch Access. When TalkBack touch exploration is active, status updates use the screen reader by default. **Settings → Voice and accessibility** has controls for automatic spoken guidance, guidance speed and preview, and detection vibration.

**Privacy and last seen.** Sampled camera images and the target description are sent over your local network to the FindIt backend on your computer. The backend processes images in memory and does not save the JPEGs or send them to a vision provider. Android's speech service handles voice commands according to the phone's speech settings. SQLite saves a description, the reported location and the time on the phone. The app presents this as a historical sighting and lets you clear it in Settings.

**Accuracy and limits.** YOLO-World uses open-vocabulary prompts, so it can search for object names beyond a fixed set of labels, and adding a supported color can help distinguish similar candidates. It can still miss small, hidden, unusual or unfamiliar objects, especially in clutter or poor lighting; its pretrained model does not know your particular belongings. Try a simpler object name (for example, “wallet” instead of a long sentence), improve lighting, or lower FINDIT_CONFIDENCE to recover weaker detections. Raise it to reduce false positives. FindIt reports camera-relative direction only and cannot describe surroundings or obstacles.

## Rebuild and verify

Open the `android` folder in Android Studio and install the Android 35 SDK when prompted. Android Gradle Plugin 8.9.3 requires JDK 17 or newer. From the `android` folder:

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

On Windows, use `.\gradlew.bat`. The APK appears at `android/app/build/outputs/apk/debug/app-debug.apk`.

In the activated Python environment, run python -m unittest -v from the backend folder to check the HTTP and detector contract. The first setup downloads model files; subsequent inference is local and needs no API key.


**License note.** The Ultralytics package is distributed under AGPL-3.0. Review its license before distributing FindIt as part of a closed-source or commercial product; Ultralytics offers a separate licensing path for those cases.
