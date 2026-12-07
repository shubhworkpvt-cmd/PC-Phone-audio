PC AUDIO - version 1 (system audio, low delay, auto-discovery)

PC (Windows 11):
  1. Install Python 3.10+ from python.org (tick "Add to PATH").
  2. Open Command Prompt in the "pc" folder:
       pip install -r requirements.txt
       python pc_sender.py
  3. If Windows Firewall asks, allow access on PRIVATE networks.
  4. Pick the audio source (usually your default speakers) and press "Start sharing".

Phone (Samsung):
  1. Open the "android" folder in Android Studio (File > Open), let Gradle sync.
  2. Connect phone by USB (USB debugging on) or use Build > Build APK, then press Run.
  3. Open the app, allow notifications, tap your PC in the list.
  4. Connect your Bluetooth headphones to the phone as usual. Audio plays there.

Tips: PC and phone on the same WiFi (5 GHz is best). Turn off "WiFi AP/client isolation"
on the router if the phone can't see the PC. Play something on the PC to hear sound.

NO ANDROID STUDIO / PYTHON NEEDED (build online, free):
  1. Make a free GitHub account, create a new repository, upload ALL files from this zip
     (keep the folders, including the hidden ".github" folder).
  2. Open the repository's "Actions" tab and wait ~5-10 minutes for "Build apps" to finish.
  3. Open the finished run and download "PCAudio-phone-apk" (install on phone) and
     "PCAudio-pc-exe" (run on PC; allow it in Windows Firewall on private networks).
