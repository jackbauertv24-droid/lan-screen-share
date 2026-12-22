'use strict';

const $ = (id) => document.getElementById(id);
const video = $('video');

const REASONS = {
  bad_code: 'That code is not correct. Check the link on the phone.',
  blocked: 'Too many attempts, or the phone just declined. Wait a minute and try again.',
  denied: 'The phone declined the request.',
  full: 'The maximum number of viewers is already connected.',
  already_waiting: 'Another tab on this computer is already waiting for approval.',
  approval_timeout: 'Nobody answered on the phone in time.',
  join_timeout: 'The connection took too long. Try again.',
  removed: 'The phone disconnected this viewer.',
  stopped: 'The phone stopped sharing.',
  network_changed: 'The phone changed networks. Open the new link shown on it.',
  media_failed: 'No direct video connection was possible. Guest and office Wi-Fi often block ' +
    'devices from talking to each other; try a home network or the phone\'s hotspot.',
};

// Everything belonging to one attempt. Callbacks from an older attempt are ignored.
let current = null;

function show(state, message, pin = '') {
  document.body.dataset.state = state;
  $('message').textContent = message;
  $('pin').textContent = pin;
}

function end(message) {
  const attempt = current;
  current = null;
  if (attempt) {
    clearTimeout(attempt.timer);
    attempt.socket.close();
    if (attempt.peer) attempt.peer.close();
  }
  video.srcObject = null; // do not leave the last frame of someone's phone on display
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  show('form', message);
}

function connect(code) {
  if (current) end('');
  const socket = new WebSocket(`ws://${location.host}/ws`);
  const attempt = { socket, peer: null, timer: 0, queue: Promise.resolve() };
  current = attempt;
  const live = () => current === attempt;
  show('waiting', 'Contacting the phone…');

  socket.onopen = () => socket.send(JSON.stringify({ type: 'join', code }));
  // One message at a time: a candidate must not overtake the offer before it.
  socket.onmessage = (event) => {
    attempt.queue = attempt.queue
      .then(() => (live() ? handle(attempt, live, JSON.parse(event.data)) : undefined))
      .catch((error) => {
        console.error(error);
        if (live()) end('Something went wrong. Try again.');
      });
  };
  // Queued as well, so an explanation that arrived just before the close is shown.
  socket.onclose = () => {
    attempt.queue = attempt.queue.then(() => {
      if (live()) end('The connection to the phone was lost.');
    });
  };
}

async function handle(attempt, live, message) {
  switch (message.type) {
    case 'pending':
      show('waiting', 'Tap Allow on the phone if it shows this number:', message.pin);
      break;
    case 'approved':
      show('waiting', 'Approved. Starting video…');
      attempt.peer = createPeer(attempt, live);
      attempt.timer = setTimeout(() => { if (live()) end(REASONS.media_failed); }, 25000);
      break;
    case 'offer': {
      await attempt.peer.setRemoteDescription({ type: 'offer', sdp: message.sdp });
      await attempt.peer.setLocalDescription();
      if (live()) {
        attempt.socket.send(JSON.stringify({ type: 'answer', sdp: attempt.peer.localDescription.sdp }));
      }
      break;
    }
    case 'ice':
      await attempt.peer.addIceCandidate({
        candidate: message.candidate, sdpMid: message.sdpMid, sdpMLineIndex: message.sdpMLineIndex,
      });
      break;
    case 'bye':
      end(REASONS[message.reason] || 'The phone closed the connection.');
      break;
  }
}

function createPeer(attempt, live) {
  const peer = new RTCPeerConnection();
  peer.ontrack = (event) => {
    if (!live()) return;
    video.srcObject = event.streams[0] || new MediaStream([event.track]);
    video.play().catch(() => { $('play').hidden = false; });
  };
  peer.onicecandidate = ({ candidate }) => {
    if (live() && candidate && candidate.candidate && attempt.socket.readyState === WebSocket.OPEN) {
      attempt.socket.send(JSON.stringify({
        type: 'ice', candidate: candidate.candidate,
        sdpMid: candidate.sdpMid, sdpMLineIndex: candidate.sdpMLineIndex,
      }));
    }
  };
  peer.onconnectionstatechange = () => {
    if (live() && peer.connectionState === 'failed') end(REASONS.media_failed);
  };
  return peer;
}

// Only a decoded frame counts as success; a negotiated track may still be black.
video.addEventListener('loadeddata', () => {
  if (!current) return;
  clearTimeout(current.timer);
  show('playing', '');
});
video.addEventListener('playing', () => { $('play').hidden = true; });

$('form').addEventListener('submit', (event) => {
  event.preventDefault();
  connect($('code').value.trim().toUpperCase());
});
$('cancel').addEventListener('click', () => end('Cancelled.'));
$('leave').addEventListener('click', () => end('You stopped watching.'));
$('play').addEventListener('click', () => video.play().catch(() => {}));
$('fullscreen').addEventListener('click', () => {
  if (document.fullscreenElement) document.exitFullscreen();
  else $('stage').requestFullscreen().catch(() => {});
});

function useLink() {
  const code = location.hash.slice(1).toUpperCase();
  if (!code) return;
  $('code').value = code;
  connect(code);
}
window.addEventListener('hashchange', useLink);
useLink();
