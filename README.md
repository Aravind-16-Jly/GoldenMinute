
# 🛡️ GoldenMinute

### Every Second Matters

GoldenMinute is an Android emergency assistance prototype designed to help users request assistance during accidents, personal safety emergencies and critical situations.

## 🎯 Problem Statement

During emergencies, people may be unable to contact their family members or request nearby assistance. Limited internet connectivity can make this situation even more challenging.

GoldenMinute explores ways to reduce these communication barriers using mobile technology.

## 🚀 Key Features

- 3-second SOS alert with cancellation option
- Emergency SMS alerts to up to 10 trusted contacts
- GPS location sharing
- Nearby device communication without internet
- Emergency SMS retry queue
- Emergency dialer access
- Voice-based adult first aid guidance
- Experimental accident and fall detection
- Flashlight and vibration alerts
- Discreet SOS mode
- Training mode for demonstrations

## 🛠️ Technology Stack

| Technology | Purpose |
|---|---|
| Kotlin | Android application development |
| Jetpack Compose | User interface |
| Material 3 | UI design |
| Google Nearby Connections | Device-to-device communication |
| Bluetooth & Wi-Fi | Nearby connectivity |
| GPS | Location tracking |
| Android SMS Manager | Emergency messages |
| Text-to-Speech | Voice guidance |
| JobScheduler | SMS retry scheduling |

## 📱 How It Works

1. Add trusted emergency contacts.
2. Grant the necessary permissions.
3. Activate the SOS button.
4. A 3-second cancellation countdown begins.
5. In live mode, the app attempts to send SMS alerts.
6. Nearby assistance can be requested from verified participating devices.
7. Failed SMS attempts may be queued for retry.

## 📂 Project Structure

    GoldenMinute/
    ├── app/
    │   ├── src/main/
    │   │   ├── java/com/goldenminute/app/
    │   │   │   ├── MainActivity.kt
    │   │   │   ├── GoldenMesh.kt
    │   │   │   └── EmergencySmsQueue.kt
    │   │   ├── res/
    │   │   └── AndroidManifest.xml
    │   └── build.gradle.kts
    ├── gradle/
    └── README.md

## ⚙️ Installation

1. Clone the repository:

   git clone https://github.com/Aravind-16-Jly/GoldenMinute.git

2. Open the project in Android Studio.
3. Install the required Android SDK.
4. Synchronize Gradle dependencies.
5. Connect a compatible Android device.
6. Build and run the application.

Use Training Mode for initial testing.

## 📸 Screenshots

Application screenshots will be added here.

## 🚧 Future Improvements

- Improve fall detection accuracy
- Improve background monitoring
- Conduct real-device connectivity tests
- Improve accessibility and user experience
- Add automated testing
- Strengthen data privacy

## ⚠️ Project Limitations

GoldenMinute is an experimental prototype, not a certified emergency or medical service.

SMS delivery depends on cellular service and device permissions. Nearby communication requires compatible participating devices. Emergency calls require user confirmation through the system dialer.

Fall detection currently requires the app to remain visible. Emergency assistance and message delivery are not guaranteed.

## 👨‍💻 Developer

**Aravind Komire**

B.Tech Information Technology Student

- GitHub: https://github.com/Aravind-16-Jly
- LinkedIn: https://www.linkedin.com/in/aravind-komire-a70a48351/

---

Built with a vision to make emergency assistance more accessible.
