# ScreenMirror

A high-performance, cross-platform screen mirroring solution that allows you to stream your Android device's screen and audio to any web browser. Also includes integrated support for Apple AirPlay mirroring via UxPlay.

## 🚀 Features

- **Real-time Mirroring**: High-fidelity screen capture from Android devices.
- **Audio Streaming**: Crystal-clear system audio streaming along with the video.
- **Web-Based Receiver**: No client software needed on the viewing device—just open a browser.
- **Modern UI**: Sleek, glassmorphic dashboard with real-time connection stats.
- **QR Code Pairing**: Easy connection between sender and receiver.
- **AirPlay Support**: Integrated UxPlay for mirroring from iOS and macOS devices.

## 🏗️ Architecture

The project consists of three main components:

1. **Android Sender (`android-sender`)**: A Kotlin-based Android application that uses the MediaProjection API for screen capture and WebSockets to stream data.
2. **Node.js Receiver (`receiver`)**: An Express & WebSocket server that manages connections and broadcasts the stream to web clients.
3. **Web UI**: A responsive frontend built with modern CSS and JavaScript for viewing the stream.

## 🛠️ Getting Started

### Prerequisites

- **Node.js**: v16+ recommended.
- **Android Studio**: For building the Android sender app.
- **Local Network**: Both devices must be on the same network.

### 1. Setup the Receiver (PC)

```bash
cd ScreenMirror/receiver
npm install
node server.js
```

The server will start at `http://localhost:3000`. Note the IP address displayed in the terminal.

### 2. Setup the Sender (Android)

1. Open the `ScreenMirror/android-sender` project in Android Studio.
2. Build and install the APK on your Android device.
3. Open the app and enter the IP address of your PC.
4. Tap **Start Mirroring** and grant the necessary permissions.

### 3. View the Stream

Open any web browser on your PC or another device on the network and navigate to `http://[YOUR-IP]:3000`.

## 🔒 Privacy & Security

- **Local Streaming**: All data stays within your local network.
- **No External Servers**: The connection is direct between your devices via the local Node.js instance.

## 📜 License

This project is for educational and personal use. See the individual components for their respective licenses.
