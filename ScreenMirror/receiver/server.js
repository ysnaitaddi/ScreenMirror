const express = require('express');
const http = require('http');
const WebSocket = require('ws');
const os = require('os');
const path = require('path');
const QRCode = require('qrcode');

const app = express();
const server = http.createServer(app);

// --- Configuration ---
const PORT = 3000;
const FRAME_WS_PATH = '/stream';    // Android sender connects here
const AUDIO_WS_PATH = '/audio-stream'; // Android sender audio connects here
const VIEWER_WS_PATH = '/view';     // Browser viewer connects here
const AUDIO_VIEWER_WS_PATH = '/audio-view'; // Browser audio viewer connects here

// --- Serve static files ---
app.use(express.static(path.join(__dirname, 'public')));

// --- Get local IP address ---
function getLocalIP() {
  const interfaces = os.networkInterfaces();
  for (const name of Object.keys(interfaces)) {
    for (const iface of interfaces[name]) {
      if (iface.family === 'IPv4' && !iface.internal) {
        return iface.address;
      }
    }
  }
  return '127.0.0.1';
}

const localIP = getLocalIP();

// --- API endpoint for connection info ---
app.get('/api/connection-info', async (req, res) => {
  const connectionUrl = `ws://${localIP}:${PORT}${FRAME_WS_PATH}`;
  try {
    const qrDataUrl = await QRCode.toDataURL(connectionUrl, {
      width: 256,
      margin: 2,
      color: { dark: '#ffffff', light: '#00000000' }
    });
    res.json({
      ip: localIP,
      port: PORT,
      wsUrl: connectionUrl,
      qrCode: qrDataUrl
    });
  } catch (err) {
    res.json({
      ip: localIP,
      port: PORT,
      wsUrl: connectionUrl,
      qrCode: null
    });
  }
});

// --- WebSocket servers ---
const streamWSS = new WebSocket.Server({ noServer: true });
const audioWSS = new WebSocket.Server({ noServer: true });
const viewerWSS = new WebSocket.Server({ noServer: true });
const audioViewerWSS = new WebSocket.Server({ noServer: true });

let senderSocket = null;
let audioSenderSocket = null;
let viewerSockets = new Set();
let audioViewerSockets = new Set();
let stats = { framesReceived: 0, bytesReceived: 0, startTime: null };
let lastAudioFormatMessage = null;

// Handle Android sender connection
streamWSS.on('connection', (ws, req) => {
  console.log('📱 Android sender connected!');

  if (senderSocket) {
    console.log('⚠️  Previous sender disconnected (replaced by new connection)');
    senderSocket.close();
  }

  senderSocket = ws;
  stats = { framesReceived: 0, bytesReceived: 0, startTime: Date.now() };

  // Notify all viewers that a sender connected
  broadcastToViewers(JSON.stringify({ type: 'sender-connected' }));

  ws.on('message', (data, isBinary) => {
    if (isBinary) {
      // Binary data = screen frame (JPEG)
      stats.framesReceived++;
      stats.bytesReceived += data.length;

      // Broadcast frame to all viewers
      for (const viewer of viewerSockets) {
        if (viewer.readyState === WebSocket.OPEN) {
          viewer.send(data, { binary: true });
        }
      }
    } else {
      // Text data = control messages
      try {
        const msg = JSON.parse(data.toString());
        if (msg.type === 'resolution') {
          broadcastToViewers(JSON.stringify({
            type: 'resolution',
            width: msg.width,
            height: msg.height
          }));
        }
      } catch (e) {
        // Ignore invalid JSON
      }
    }
  });

  ws.on('close', () => {
    console.log('📱 Android sender disconnected');
    senderSocket = null;
    broadcastToViewers(JSON.stringify({ type: 'sender-disconnected' }));
  });

  ws.on('error', (err) => {
    console.error('Sender WebSocket error:', err.message);
  });
});

// Handle Android audio sender connection
audioWSS.on('connection', (ws) => {
  console.log('🎤 Android audio sender connected!');

  if (audioSenderSocket) {
    console.log('⚠️  Previous audio sender disconnected (replaced by new connection)');
    audioSenderSocket.close();
  }

  audioSenderSocket = ws;
  broadcastToAudioViewers(JSON.stringify({ type: 'audio-sender-connected' }));

  ws.on('message', (data, isBinary) => {
    if (isBinary) {
      // Binary data = PCM audio chunk
      for (const viewer of audioViewerSockets) {
        if (viewer.readyState === WebSocket.OPEN) {
          viewer.send(data, { binary: true });
        }
      }
    } else {
      // Text data = audio control messages (format, etc.)
      const text = data.toString();
      try {
        const msg = JSON.parse(text);
        if (msg.type === 'audio-format') {
          lastAudioFormatMessage = text;
        }
      } catch (e) {
        // Keep forwarding even if JSON parsing fails
      }
      broadcastToAudioViewers(text);
    }
  });

  ws.on('close', () => {
    console.log('🎤 Android audio sender disconnected');
    audioSenderSocket = null;
    lastAudioFormatMessage = null;
    broadcastToAudioViewers(JSON.stringify({ type: 'audio-sender-disconnected' }));
  });

  ws.on('error', (err) => {
    console.error('Audio sender WebSocket error:', err.message);
  });
});

// Handle browser viewer connections
viewerWSS.on('connection', (ws) => {
  console.log('🖥️  Viewer connected');
  viewerSockets.add(ws);

  // Tell viewer if sender is already connected
  if (senderSocket && senderSocket.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify({ type: 'sender-connected' }));
  }

  ws.on('close', () => {
    console.log('🖥️  Viewer disconnected');
    viewerSockets.delete(ws);
  });

  ws.on('error', (err) => {
    console.error('Viewer WebSocket error:', err.message);
  });
});

// Handle browser audio viewer connections
audioViewerWSS.on('connection', (ws) => {
  console.log('🔊 Audio viewer connected');
  audioViewerSockets.add(ws);

  if (audioSenderSocket && audioSenderSocket.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify({ type: 'audio-sender-connected' }));
    if (lastAudioFormatMessage) {
      ws.send(lastAudioFormatMessage);
    }
  }

  ws.on('close', () => {
    console.log('🔊 Audio viewer disconnected');
    audioViewerSockets.delete(ws);
  });

  ws.on('error', (err) => {
    console.error('Audio viewer WebSocket error:', err.message);
  });
});

function broadcastToViewers(message) {
  for (const viewer of viewerSockets) {
    if (viewer.readyState === WebSocket.OPEN) {
      viewer.send(message);
    }
  }
}

function broadcastToAudioViewers(message) {
  for (const viewer of audioViewerSockets) {
    if (viewer.readyState === WebSocket.OPEN) {
      viewer.send(message);
    }
  }
}

// --- Route WebSocket upgrades to the correct server ---
server.on('upgrade', (request, socket, head) => {
  const pathname = request.url;

  if (pathname === FRAME_WS_PATH) {
    streamWSS.handleUpgrade(request, socket, head, (ws) => {
      streamWSS.emit('connection', ws, request);
    });
  } else if (pathname === AUDIO_WS_PATH) {
    audioWSS.handleUpgrade(request, socket, head, (ws) => {
      audioWSS.emit('connection', ws, request);
    });
  } else if (pathname === VIEWER_WS_PATH) {
    viewerWSS.handleUpgrade(request, socket, head, (ws) => {
      viewerWSS.emit('connection', ws, request);
    });
  } else if (pathname === AUDIO_VIEWER_WS_PATH) {
    audioViewerWSS.handleUpgrade(request, socket, head, (ws) => {
      audioViewerWSS.emit('connection', ws, request);
    });
  } else {
    socket.destroy();
  }
});

// --- Stats endpoint ---
app.get('/api/stats', (req, res) => {
  const uptime = stats.startTime ? Math.floor((Date.now() - stats.startTime) / 1000) : 0;
  const fps = uptime > 0 ? (stats.framesReceived / uptime).toFixed(1) : 0;
  res.json({
    connected: senderSocket !== null,
    viewers: viewerSockets.size,
    framesReceived: stats.framesReceived,
    mbReceived: (stats.bytesReceived / (1024 * 1024)).toFixed(2),
    uptime,
    fps
  });
});

// --- Start server ---
server.listen(PORT, '0.0.0.0', () => {
  console.log('');
  console.log('══════════════════════════════════════════════════');
  console.log('         Screen Mirror Receiver');
  console.log('══════════════════════════════════════════════════');
  console.log(`  Web UI:     http://localhost:${PORT}`);
  console.log(`  Local IP:   ${localIP}`);
  console.log(`  Stream WS:  ws://${localIP}:${PORT}${FRAME_WS_PATH}`);
  console.log('──────────────────────────────────────────────────');
  console.log('  Open the Web UI in your browser to start!');
  console.log('══════════════════════════════════════════════════');
  console.log('');
});
