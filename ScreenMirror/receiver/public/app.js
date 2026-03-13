// ===== Screen Mirror Receiver - Client App =====

class ScreenMirrorViewer {
    constructor() {
        this.ws = null;
        this.audioWs = null;
        this.connectionScreen = document.getElementById('connection-screen');
        this.mirrorScreen = document.getElementById('mirror-screen');
        this.mirrorDisplay = document.getElementById('mirror-display');
        this.toolbar = document.getElementById('toolbar');
        this.statusBadge = document.getElementById('status-badge');
        this.toolbarStats = document.getElementById('toolbar-stats');
        this.frameCount = 0;
        this.lastFpsTime = Date.now();
        this.fps = 0;

        // Audio playback state (PCM16 mono stream)
        this.audioContext = null;
        this.audioGainNode = null;
        this.audioSampleRate = 16000;
        this.audioChannels = 1;
        this.nextAudioTime = 0;
        this.audioEnabled = true;
        this.audioConnected = false;

        this.init();
    }

    async init() {
        await this.loadConnectionInfo();
        this.connectWebSocket();
        this.connectAudioWebSocket();
        this.setupControls();
        this.setupToolbarAutoHide();
        this.setupAudioUnlock();

        document.addEventListener('fullscreenchange', () => this.updateFullscreenUI());
        this.updateFullscreenUI();
        this.updateAudioUI();
    }

    async loadConnectionInfo() {
        try {
            const res = await fetch('/api/connection-info');
            const info = await res.json();

            document.getElementById('ip-display').textContent = info.ip;
            document.getElementById('port-display').textContent = info.port;

            if (info.qrCode) {
                const qrContainer = document.getElementById('qr-code');
                qrContainer.innerHTML = `<img src="${info.qrCode}" alt="QR Code" />`;
            }
        } catch (err) {
            console.error('Failed to load connection info:', err);
        }
    }

    connectWebSocket() {
        const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
        const wsUrl = `${protocol}//${location.host}/view`;

        this.ws = new WebSocket(wsUrl);
        this.ws.binaryType = 'arraybuffer';

        this.ws.onopen = () => {
            console.log('Viewer WebSocket connected');
        };

        this.ws.onmessage = (event) => {
            if (event.data instanceof ArrayBuffer) {
                this.renderFrame(event.data);
            } else {
                try {
                    const msg = JSON.parse(event.data);
                    this.handleControlMessage(msg);
                } catch (e) {
                    // Ignore invalid control payloads
                }
            }
        };

        this.ws.onclose = () => {
            console.log('Viewer WebSocket disconnected, reconnecting in 2s...');
            setTimeout(() => this.connectWebSocket(), 2000);
        };

        this.ws.onerror = (err) => {
            console.error('Viewer WebSocket error:', err);
        };
    }

    connectAudioWebSocket() {
        const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
        const wsUrl = `${protocol}//${location.host}/audio-view`;

        this.audioWs = new WebSocket(wsUrl);
        this.audioWs.binaryType = 'arraybuffer';

        this.audioWs.onopen = () => {
            console.log('Audio WebSocket connected');
        };

        this.audioWs.onmessage = (event) => {
            if (event.data instanceof ArrayBuffer) {
                this.renderAudioChunk(event.data);
            } else {
                try {
                    const msg = JSON.parse(event.data);
                    this.handleAudioControlMessage(msg);
                } catch (e) {
                    // Ignore invalid audio control payloads
                }
            }
        };

        this.audioWs.onclose = () => {
            this.audioConnected = false;
            this.updateAudioUI();
            console.log('Audio WebSocket disconnected, reconnecting in 2s...');
            setTimeout(() => this.connectAudioWebSocket(), 2000);
        };

        this.audioWs.onerror = (err) => {
            console.error('Audio WebSocket error:', err);
        };
    }

    handleControlMessage(msg) {
        switch (msg.type) {
            case 'sender-connected':
                this.showMirrorScreen();
                break;
            case 'sender-disconnected':
                this.showConnectionScreen();
                break;
            case 'resolution':
                console.log(`Sender resolution: ${msg.width}x${msg.height}`);
                break;
        }
    }

    handleAudioControlMessage(msg) {
        switch (msg.type) {
            case 'audio-format':
                if (typeof msg.sampleRate === 'number') {
                    this.audioSampleRate = msg.sampleRate;
                }
                if (typeof msg.channels === 'number') {
                    this.audioChannels = msg.channels;
                }
                break;
            case 'audio-sender-connected':
                this.audioConnected = true;
                this.updateAudioUI();
                break;
            case 'audio-sender-disconnected':
                this.audioConnected = false;
                this.nextAudioTime = 0;
                this.updateAudioUI();
                break;
        }
    }

    renderFrame(data) {
        const blob = new Blob([data], { type: 'image/jpeg' });
        const url = URL.createObjectURL(blob);

        if (this.mirrorDisplay._prevUrl) {
            URL.revokeObjectURL(this.mirrorDisplay._prevUrl);
        }

        this.mirrorDisplay.src = url;
        this.mirrorDisplay._prevUrl = url;

        this.frameCount++;
        const now = Date.now();
        if (now - this.lastFpsTime >= 1000) {
            this.fps = this.frameCount;
            this.frameCount = 0;
            this.lastFpsTime = now;
            this.toolbarStats.textContent = `${this.fps} FPS`;
        }
    }

    async ensureAudioContext() {
        if (!this.audioContext) {
            this.audioContext = new (window.AudioContext || window.webkitAudioContext)();
            this.audioGainNode = this.audioContext.createGain();
            this.audioGainNode.connect(this.audioContext.destination);
            this.audioGainNode.gain.value = this.audioEnabled ? 1 : 0;
        }

        if (this.audioContext.state !== 'running') {
            try {
                await this.audioContext.resume();
            } catch (err) {
                // Resume can fail before user gesture; ignore until unlocked
            }
        }
    }

    renderAudioChunk(arrayBuffer) {
        if (!this.audioEnabled) return;
        if (!this.audioConnected) return;
        if (!(arrayBuffer instanceof ArrayBuffer)) return;

        if (!this.audioContext || this.audioContext.state !== 'running') return;

        const pcm16 = new Int16Array(arrayBuffer);
        if (pcm16.length === 0) return;

        const audioBuffer = this.audioContext.createBuffer(1, pcm16.length, this.audioSampleRate);
        const channelData = audioBuffer.getChannelData(0);

        for (let i = 0; i < pcm16.length; i++) {
            channelData[i] = Math.max(-1, Math.min(1, pcm16[i] / 32768));
        }

        const source = this.audioContext.createBufferSource();
        source.buffer = audioBuffer;
        source.connect(this.audioGainNode);

        const leadTime = 0.04;
        if (this.nextAudioTime < this.audioContext.currentTime + leadTime) {
            this.nextAudioTime = this.audioContext.currentTime + leadTime;
        }

        source.start(this.nextAudioTime);
        this.nextAudioTime += audioBuffer.duration;
    }

    setupAudioUnlock() {
        const unlock = async () => {
            await this.ensureAudioContext();
        };

        document.addEventListener('click', unlock, { passive: true });
        document.addEventListener('touchstart', unlock, { passive: true });
    }

    showMirrorScreen() {
        this.connectionScreen.classList.remove('active');
        this.mirrorScreen.classList.add('active');
        this.updateFullscreenUI();
        this.ensureAudioContext();
    }

    showConnectionScreen() {
        this.mirrorScreen.classList.remove('active');
        this.connectionScreen.classList.add('active');
        this.statusBadge.innerHTML = `
      <span class="status-dot waiting"></span>
      Waiting for connection...
    `;

        if (document.fullscreenElement) {
            document.exitFullscreen();
        }

        this.nextAudioTime = 0;
        this.updateFullscreenUI();
    }

    setupControls() {
        const fullscreenBtn = document.getElementById('btn-fullscreen');
        const audioBtn = document.getElementById('btn-audio');

        fullscreenBtn.addEventListener('click', () => this.toggleFullscreen());

        document.getElementById('btn-disconnect').addEventListener('click', () => {
            this.showConnectionScreen();
        });

        if (audioBtn) {
            audioBtn.addEventListener('click', async () => {
                this.audioEnabled = !this.audioEnabled;
                await this.ensureAudioContext();
                if (this.audioGainNode) {
                    this.audioGainNode.gain.value = this.audioEnabled ? 1 : 0;
                }
                this.updateAudioUI();
            });
        }

        this.mirrorDisplay.addEventListener('dblclick', () => {
            this.toggleFullscreen();
        });
    }

    setupToolbarAutoHide() {
        let hideTimer = null;

        const showToolbar = () => {
            this.toolbar.classList.remove('hidden');
            clearTimeout(hideTimer);
            hideTimer = setTimeout(() => {
                if (this.mirrorScreen.classList.contains('active')) {
                    this.toolbar.classList.add('hidden');
                }
            }, 3000);
        };

        document.addEventListener('mousemove', showToolbar);
        document.addEventListener('touchstart', showToolbar);
    }

    async toggleFullscreen() {
        try {
            if (document.fullscreenElement) {
                await document.exitFullscreen();
            } else {
                await this.mirrorScreen.requestFullscreen();
            }
        } catch (err) {
            console.error('Fullscreen toggle failed:', err);
        }
    }

    updateFullscreenUI() {
        const fullscreenBtn = document.getElementById('btn-fullscreen');
        if (!fullscreenBtn) return;

        const isFullscreen = document.fullscreenElement !== null;
        fullscreenBtn.title = isFullscreen ? 'Exit Fullscreen' : 'Toggle Fullscreen';
    }

    updateAudioUI() {
        const audioBtn = document.getElementById('btn-audio');
        if (!audioBtn) return;

        if (!this.audioConnected) {
            audioBtn.title = 'Audio not connected';
            audioBtn.style.opacity = '0.5';
            return;
        }

        audioBtn.style.opacity = '1';
        audioBtn.title = this.audioEnabled ? 'Mute Audio' : 'Unmute Audio';
    }
}

document.addEventListener('DOMContentLoaded', () => {
    new ScreenMirrorViewer();
});
