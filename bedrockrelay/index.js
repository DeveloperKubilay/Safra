const http = require('http');
const dgram = require('dgram');
const crypto = require('crypto');
const net = require('net');
const elenora = require('elenora');
const config = require('./config.json');

elenora.connect(console, {
  filename: 'logs/app.log',
  maxSize: 50 * 1024 * 1024,
  backupCount: 300,
  continueFromLast: true,
  interval: 5000,
  timestamp: false
});

const sessions = new Map();
const usedPorts = new Set();
const ipSessions = new Map();
const attackLog = new Map();
let globalBytes = 0, globalWindow = Date.now();
const HOST_HELLO = Buffer.from('BRLY_HOST');
const HOST_OK = Buffer.from('BRLY_OK');
const TCP_HELLO_PREFIX = 'BRLY_TCP1 ';
const TCP_OK = Buffer.from('BRLY_TCP_OK\n');
const [TCP_OPEN, TCP_DATA, TCP_CLOSE, TCP_PING, TCP_PONG] = [1, 2, 3, 4, 5];
const MAX_TCP_CONNS = config.maxTcpConnectionsPerSession || 32;
const TCP_IDLE_MS = (config.tcpIdleTimeoutSeconds || 30) * 1000;
const MAX_TCP_CONN_BYTES = config.maxTcpBytesPerConnection || 262144;
const MAX_TCP_FRAME = 65536;
const cleanIp = ip => ip?.replace(/^::ffff:/, '');
const key = rinfo => `${cleanIp(rinfo.address)}:${rinfo.port}`;
const createUdpSocket = () => dgram.createSocket({ type: config.udpType || 'udp4', ipv6Only: false });
const log = (event, message) => console.log(`[${new Date().toISOString()}] [${event}] ${message}`);
const formatBytes = bytes => bytes < 1024 ? `${bytes} B` : bytes < 1048576
  ? `${(bytes / 1024).toFixed(1)} KiB`
  : `${(bytes / 1048576).toFixed(1)} MiB`;
const sendJson = (res, status, body) => {
  res.writeHead(status, { 'content-type': 'application/json' });
  res.end(JSON.stringify(body));
};

function logAttack(type, ip, extra) {
  const k = `${type}:${ip}`;
  const now = Date.now();
  const last = attackLog.get(k) || 0;
  if (now - last < 10000) return;
  attackLog.set(k, now);
  log('ATTACK', `type=${type} ip=${ip} ${extra}`);
}

function allowTraffic(session, bytes) {
  const now = Date.now();
  if (now - session.window >= 1000) session.window = now, session.windowBytes = 0;
  if (now - globalWindow >= 1000) globalWindow = now, globalBytes = 0;
  if (session.totalBytes + bytes > config.sessionTotalBytes) {
    logAttack('traffic-limit', session.hostip, `port=${session.port} token=${session.token} totalBytes=${formatBytes(session.totalBytes)} limit=${formatBytes(config.sessionTotalBytes)}`);
    return closeSession(session.token, 'traffic-limit') && false;
  }
  if (session.windowBytes + bytes > config.sessionBandwidthBytesPerSecond) {
    logAttack('bandwidth-flood', session.hostip, `port=${session.port} token=${session.token} windowBytes=${formatBytes(session.windowBytes)} bps-limit=${formatBytes(config.sessionBandwidthBytesPerSecond)}`);
    return false;
  }
  if (globalBytes + bytes > config.totalBandwidthBytesPerSecond) {
    logAttack('global-bandwidth-flood', session.hostip, `port=${session.port} globalBytes=${formatBytes(globalBytes)} global-limit=${formatBytes(config.totalBandwidthBytesPerSecond)}`);
    return false;
  }
  session.windowBytes += bytes;
  session.totalBytes += bytes;
  globalBytes += bytes;
  return true;
}

function sendTcpFrame(socket, type, connId, payload = Buffer.alloc(0)) {
  if (!socket || socket.destroyed) return;
  const frame = Buffer.allocUnsafe(7 + payload.length);
  frame[0] = type;
  frame.writeUInt16BE(connId, 1);
  frame.writeUInt32BE(payload.length, 3);
  if (payload.length) payload.copy(frame, 7);
  socket.write(frame);
}

function closePlayerTcp(session, connId, force, notifyHost = false) {
  const conn = session.tcpConns.get(connId);
  if (!conn) return;
  session.tcpConns.delete(connId);
  if (force) conn.socket.destroy();
  else conn.socket.end();
  if (notifyHost && session.hostTcp) sendTcpFrame(session.hostTcp, TCP_CLOSE, connId);
}

function sendPlayerTcpData(session, connId, conn, data) {
  if (!session.hostTcp || session.hostTcp.destroyed) { closePlayerTcp(session, connId, true); return false; }
  conn.bytes += data.length;
  if (conn.bytes > MAX_TCP_CONN_BYTES || !allowTraffic(session, data.length * 2)) {
    closePlayerTcp(session, connId, true, true);
    return false;
  }
  session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
  for (let i = 0; i < data.length; i += MAX_TCP_FRAME) {
    sendTcpFrame(session.hostTcp, TCP_DATA, connId, data.subarray(i, i + MAX_TCP_FRAME));
  }
  return true;
}

function tokensEqual(a, b) {
  const bufA = Buffer.from(String(a || ''), 'utf8');
  const bufB = Buffer.from(String(b || ''), 'utf8');
  return bufA.length === bufB.length && crypto.timingSafeEqual(bufA, bufB);
}

function attachHostTcp(session, socket, leftover) {
  if (session.hostTcp && session.hostTcp !== socket) session.hostTcp.destroy();
  session.hostTcp = socket;
  session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
  session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
  socket.removeAllListeners('timeout');
  socket.setTimeout(0);
  socket.setNoDelay(true);
  socket.setKeepAlive(true, 15000);
  socket.write(TCP_OK);
  log(`HOST:${session.port}`, `tcp tunnel connected endpoint=${cleanIp(socket.remoteAddress)} token=${session.token}`);

  let buf = leftover;
  const processBuffer = () => {
    while (buf.length >= 7) {
      const type = buf[0], connId = buf.readUInt16BE(1), len = buf.readUInt32BE(3);
      if (len > MAX_TCP_FRAME) { socket.destroy(); return; }
      if (buf.length < 7 + len) break;
      const payload = buf.subarray(7, 7 + len);
      buf = buf.subarray(7 + len);
      if (type === TCP_PING) {
        session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
        session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
        sendTcpFrame(socket, TCP_PONG, 0);
      } else if (type === TCP_CLOSE) {
        closePlayerTcp(session, connId, false, false);
      } else if (type === TCP_DATA) {
        const conn = session.tcpConns.get(connId);
        if (!conn || conn.socket.destroyed) continue;
        conn.bytes += len;
        if (conn.bytes > MAX_TCP_CONN_BYTES || !allowTraffic(session, len * 2)) {
          closePlayerTcp(session, connId, true, true);
          continue;
        }
        session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
        session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
        conn.socket.write(payload);
      }
    }
  };
  socket.on('data', chunk => { buf = buf.length ? Buffer.concat([buf, chunk]) : chunk; processBuffer(); });
  const teardown = () => {
    if (session.hostTcp === socket) {
      session.hostTcp = null;
      for (const connId of [...session.tcpConns.keys()]) closePlayerTcp(session, connId, true, false);
    }
  };
  socket.on('close', teardown);
  socket.on('error', teardown);
  if (buf.length) processBuffer();
}

function attachPlayerTcp(session, socket, firstData) {
  if (!session.hostTcp || session.hostTcp.destroyed || session.tcpConns.size >= MAX_TCP_CONNS) return socket.destroy();
  let connId = session.nextTcpId;
  while (session.tcpConns.has(connId)) connId = connId === 65535 ? 1 : connId + 1;
  session.nextTcpId = connId === 65535 ? 1 : connId + 1;

  const conn = { socket, bytes: 0 };
  session.tcpConns.set(connId, conn);
  socket.removeAllListeners('timeout');
  socket.setNoDelay(true);
  socket.setTimeout(TCP_IDLE_MS, () => closePlayerTcp(session, connId, true, true));
  sendTcpFrame(session.hostTcp, TCP_OPEN, connId, Buffer.from(cleanIp(socket.remoteAddress) || '', 'utf8'));
  if (firstData.length && !sendPlayerTcpData(session, connId, conn, firstData)) return;
  socket.on('data', chunk => sendPlayerTcpData(session, connId, conn, chunk));
  socket.on('end', () => closePlayerTcp(session, connId, false, true));
  socket.on('close', () => closePlayerTcp(session, connId, false, true));
  socket.on('error', () => closePlayerTcp(session, connId, true, true));
}

function handleTcpConnection(session, socket) {
  let head = Buffer.alloc(0);
  const onFirstData = chunk => {
    head = head.length ? Buffer.concat([head, chunk]) : chunk;
    const prefixText = head.subarray(0, TCP_HELLO_PREFIX.length).toString('latin1');
    if (head.length < TCP_HELLO_PREFIX.length && TCP_HELLO_PREFIX.startsWith(prefixText)) return;
    if (prefixText === TCP_HELLO_PREFIX) {
      const nl = head.indexOf(10);
      if (nl === -1) { if (head.length > 96) socket.destroy(); return; }
      socket.off('data', onFirstData);
      const token = head.subarray(TCP_HELLO_PREFIX.length, nl).toString('utf8').trim();
      if (!tokensEqual(token, session.token)) return socket.destroy();
      return attachHostTcp(session, socket, head.subarray(nl + 1));
    }
    socket.off('data', onFirstData);
    attachPlayerTcp(session, socket, head);
  };
  socket.on('data', onFirstData);
  socket.on('error', () => {});
  socket.setTimeout(10000, () => { if (head.length === 0) socket.destroy(); });
}

function closeSession(token, reason = 'requested') {
  const session = sessions.get(token);
  if (!session) return false;
  sessions.delete(token);
  usedPorts.delete(session.port);
  const ipSessionCount = Math.max(0, (ipSessions.get(session.hostip) || 1) - 1);
  if (ipSessionCount === 0) ipSessions.delete(session.hostip);
  else ipSessions.set(session.hostip, ipSessionCount);
  session.socket.close();
  if (session.tcpServer) session.tcpServer.close();
  if (session.hostTcp) session.hostTcp.destroy();
  for (const conn of session.tcpConns.values()) conn.socket.destroy();
  session.tcpConns.clear();
  const uptime = Math.round((Date.now() - session.createdAt) / 1000);
  log(`SESSION:${session.port}`, `closed reason=${reason} token=${token} uptime=${uptime}s peakPlayers=${session.peakPlayers} traffic=${formatBytes(session.totalBytes)} active=${sessions.size}`);
  return true;
}

function removePlayer(session, playerKey, reason = 'idle-timeout') {
  const player = session.players.get(playerKey);
  if (!player) return;
  session.players.delete(playerKey);
  session.playersById.delete(player.id);
  log(`PLAYER:${session.port}#${player.id}`, `left reason=${reason} players=${session.players.size}/${config.maxPlayersPerSession}`);
}

function createSession(res, hostip, nethernet = false) {
  hostip = cleanIp(hostip);
  if (net.isIP(hostip) === 0) return sendJson(res, 400, { error: 'Gecerli hostip gerekli.' });
  if ((ipSessions.get(hostip) || 0) >= config.maxSessionsPerIp) {
    log('REJECT', `session-limit ip=${hostip} current=${ipSessions.get(hostip)} max=${config.maxSessionsPerIp}`);
    return sendJson(res, 429, { error: 'Bu IP session limitine ulasti.' });
  }

  const freePorts = [];
  for (let i = config.udpPortStart; i <= config.udpPortEnd; i++) {
    if (!usedPorts.has(i)) freePorts.push(i);
  }
  if (!freePorts.length) return sendJson(res, 503, { error: 'Bos relay portu yok.' });
  const port = freePorts[crypto.randomInt(freePorts.length)];

  const token = crypto.randomBytes(24).toString('hex');
  const socket = createUdpSocket();
  const now = Date.now();
  const session = {
    token, socket, port, hostip, nethernet, tcpServer: null, hostTcp: null, tcpConns: new Map(), nextTcpId: 1,
    host: null, players: new Map(), playersById: new Map(), nextPlayerId: 1,
    createdAt: now, window: now, windowBytes: 0, totalBytes: 0, peakPlayers: 0,
    hostExpiresAt: now + config.hostTimeoutSeconds * 1000,
    expiresAt: now + config.sessionTimeoutSeconds * 1000,
    maxExpiresAt: now + config.sessionMaxLifetimeSeconds * 1000
  };
  usedPorts.add(port);
  ipSessions.set(hostip, (ipSessions.get(hostip) || 0) + 1);

  socket.on('message', (data, rinfo) => {
    const senderKey = key(rinfo);
    if (!session.host) {
      if (cleanIp(rinfo.address) !== session.hostip || !data.equals(HOST_HELLO)) return;
      session.host = rinfo;
      session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
      session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
      socket.send(HOST_OK, rinfo.port, rinfo.address);
      log(`HOST:${port}`, `registered endpoint=${key(rinfo)} token=${token}`);
      return;
    }

    if (data.equals(HOST_HELLO) && cleanIp(rinfo.address) === session.hostip) {
      const previousHost = key(session.host);
      session.host = rinfo;
      session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
      session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
      socket.send(HOST_OK, rinfo.port, rinfo.address);
      if (previousHost !== senderKey) log(`HOST:${port}`, `endpoint changed ${previousHost} -> ${senderKey}`);
      return;
    }

    if (senderKey === key(session.host)) {
      if (data.length < 3) return;
      const player = session.playersById.get(data.readUInt16BE(0));
      if (!player || !allowTraffic(session, data.length * 2 - 2)) return;
      player.lastSeen = Date.now();
      session.hostExpiresAt = Date.now() + config.hostTimeoutSeconds * 1000;
      session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
      socket.send(data.subarray(2), player.port, player.address);
      return;
    }

    let player = session.players.get(senderKey);
    if (!player && session.players.size >= config.maxPlayersPerSession) return;
    if (!player) {
      let id = session.nextPlayerId;
      while (session.playersById.has(id)) id = id === 65535 ? 1 : id + 1;
      session.nextPlayerId = id === 65535 ? 1 : id + 1;
      player = { id, address: rinfo.address, port: rinfo.port, lastSeen: Date.now() };
      session.players.set(senderKey, player);
      session.playersById.set(id, player);
      session.peakPlayers = Math.max(session.peakPlayers, session.players.size);
      log(`PLAYER:${port}#${id}`, `joined endpoint=${senderKey} players=${session.players.size}/${config.maxPlayersPerSession}`);
    }
    const frame = Buffer.allocUnsafe(data.length + 2);
    frame.writeUInt16BE(player.id, 0);
    data.copy(frame, 2);
    if (!allowTraffic(session, data.length + frame.length)) return;
    socket.send(frame, session.host.port, session.host.address);
    player.lastSeen = Date.now();
    session.expiresAt = Date.now() + config.sessionTimeoutSeconds * 1000;
  });
  socket.once('error', error => {
    log(`ERROR:${port}`, `UDP ${error.code || 'error'}: ${error.message}`);
    if (!closeSession(token, 'udp-error')) {
      usedPorts.delete(port);
      ipSessions.set(hostip, Math.max(0, (ipSessions.get(hostip) || 1) - 1));
    }
    if (!res.headersSent) sendJson(res, 503, { error: 'UDP portu acilamadi.' });
  });
  socket.bind(port, config.udpHost, () => {
    const finalize = () => {
      sessions.set(token, session);
      log(`SESSION:${port}`, `created host=${hostip} mode=${nethernet ? 'nethernet' : 'raknet'} token=${token} active=${sessions.size}`);
      sendJson(res, 201, { token, ip: config.publicHost, port });
    };
    if (!nethernet) return finalize();
    const tcpServer = net.createServer(tcpSocket => handleTcpConnection(session, tcpSocket));
    session.tcpServer = tcpServer;
    tcpServer.once('error', error => {
      log(`ERROR:${port}`, `TCP ${error.code || 'error'}: ${error.message}`);
      if (!closeSession(token, 'tcp-error')) {
        socket.close();
        usedPorts.delete(port);
        ipSessions.set(hostip, Math.max(0, (ipSessions.get(hostip) || 1) - 1));
      }
      if (!res.headersSent) sendJson(res, 503, { error: 'TCP portu acilamadi.' });
    });
    const tcpHost = config.tcpHost || config.udpHost;
    tcpServer.listen({ port, host: tcpHost, ipv6Only: false }, finalize);
  });
}

const server = http.createServer((req, res) => {
  if (req.headers.authorization !== `Bearer ${config.apiToken}`) {
    const ip = req.socket.remoteAddress;
    logAttack('auth-fail', cleanIp(ip), `method=${req.method} url=${req.url}`);
    return sendJson(res, 401, { error: 'Gecersiz API token.' });
  }
  if (req.method === 'POST' && req.url === '/create-session') {
    let body = '';
    req.on('data', chunk => { if ((body += chunk).length > 1000) req.destroy(); });
    req.on('end', () => {
      try {
        const parsed = JSON.parse(body);
        createSession(res, parsed.hostip, Boolean(parsed.nethernet));
      }
      catch { sendJson(res, 400, { error: 'Gecersiz JSON.' }); }
    });
    return;
  }
  if (req.method === 'DELETE' && req.url.startsWith('/session/')) {
    const ok = closeSession(req.url.slice(9), 'api-delete');
    return sendJson(res, ok ? 200 : 404, { ok });
  }
  if (req.method === 'GET' && req.url === '/status') {
    const players = [...sessions.values()].reduce((sum, session) => sum + session.players.size, 0);
    return sendJson(res, 200, { sessions: sessions.size, players, ports: [...usedPorts], globalBytes });
  }
  sendJson(res, 404, { error: 'Endpoint bulunamadi.' });
});

setInterval(() => {
  const now = Date.now();
  for (const [token, session] of sessions) {
    for (const [playerKey, player] of session.players) {
      if (now - player.lastSeen >= config.playerTimeoutSeconds * 1000) removePlayer(session, playerKey);
    }
    if (now >= session.maxExpiresAt) closeSession(token, 'max-lifetime');
    else if (now >= session.hostExpiresAt) closeSession(token, 'host-timeout');
    else if (now >= session.expiresAt) closeSession(token, 'session-timeout');
  }
  for (const [k, t] of attackLog) {
    if (now - t > 60000) attackLog.delete(k);
  }
}, 10_000).unref();

server.listen(config.httpPort, config.httpHost, () => {
  log('READY', `HTTP ${config.httpHost}:${config.httpPort} | UDP ${config.udpHost}:${config.udpPortStart}-${config.udpPortEnd} | public=${config.publicHost}`);
});