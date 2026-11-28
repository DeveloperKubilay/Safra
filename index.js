require("dotenv").config({ quiet: true });
const Fastify = require("fastify");
const elenora = require('elenora');
const { randomBytes } = require("node:crypto");
const config = require("./config.json");

const app = Fastify({
    logger: false,
    trustProxy: true,
    connectionTimeout: 120000,
    requestTimeout: config.TCP_CONNECTION_TIMEOUT
});
const sessions = new Map();
const ABC = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const RelayWaiters = [];
const SessionWaiters = [];//Zaman aşımı için koruma (ana sistemde işlevi yoktur)
const activeSessionsByIp = new Map();//Zaman aşımı için koruma (ana sistemde işlevi yoktur)
let nextSseKeepAlive = Date.now() + config.SSE_KEEPALIVE_INTERVAL;
let bedrockLatestServer = 0;

function changeActiveSessionCount(ip, delta) {
    const count = Math.max(0, (activeSessionsByIp.get(ip) || 0) + delta);
    if (count === 0) activeSessionsByIp.delete(ip);
    else activeSessionsByIp.set(ip, count);
}

elenora.connect(console, {
    filename: 'logs/app.log',
    maxSize: config.MAX_LOG_SIZE || 1024 * 1024 * 1024,//1gb
    backupCount: config.LOG_BACKUP_COUNT || 5,//1gb *5 
    continueFromLast: true,
    interval: 5000,
    timestamp: false
});

function networkControl(network) {
    if (!Array.isArray(network) || network.length !== 3) return "Network must be in the format protocol:ip:port";
    const [protocol, ip, port] = network;
    if (protocol !== "ipv4" && protocol !== "ipv6") return "Invalid protocol"
    if (protocol === "ipv4" && !/^(\d{1,3}\.){3}\d{1,3}$/.test(ip)) return "Invalid IPv4 address"
    if (protocol === "ipv6" && (!ip || !ip.includes(":"))) return "Invalid IPv6 address"
    if (isNaN(port) || port < 1 || port > 65535) return "Invalid port"
    return null;
}

function codeCheck(code) {
    if (typeof code !== "string" || code.length < 8 || code.length > 16) return true;
    return null
}

const turnKeys = (process.env.TURN_KEY_ID || "").split(",");
const turnTokens = (process.env.TURN_KEY_API_TOKEN || "").split(",");
let turnLatestAccount = 0;

async function getTurnCredentials(customIdentifier) {
    if (!turnKeys.length) return null;
    const i = turnLatestAccount;
    turnLatestAccount = (turnLatestAccount + 1) % turnKeys.length;
    try {
        const response = await fetch(
            `https://rtc.live.cloudflare.com/v1/turn/keys/${turnKeys[i].trim()}/credentials/generate-ice-servers`,
            {
                method: "POST",
                headers: {
                    "Authorization": `Bearer ${turnTokens[i]?.trim()}`,
                    "Content-Type": "application/json"
                },
                body: JSON.stringify({ ttl: config.TURN_TTL, customIdentifier: customIdentifier || null })
            }
        );

        if (!response.ok) return null;
        return (await response.json()).iceServers[1];
    } catch {
        return null;
    }
}

function eventStream(res, persistent = false) {
    res.raw.setHeader("Content-Type", "text/event-stream");
    res.raw.setHeader("Cache-Control", "no-cache");
    res.raw.setHeader("Connection", "keep-alive");
    res.hijack();
    res.raw.flushHeaders();

    if (persistent && res.raw.socket) {
        res.raw.socket.setTimeout(0);
        res.raw.socket.setKeepAlive(true, config.TCP_CONNECTION_TIMEOUT);
    }
}


const eventMessage = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;

app.post("/session-create", async (req, res) => {//Voicechat ve stunipsi ile beraber yollanır
    req.ip = req.headers["cf-connecting-ip"] || req.ip;
    if (req.body.network != null) {
        const networkValidation = networkControl(req.body.network);
        if (networkValidation) return res.code(400).send(networkValidation);
    }

    if (req.body.hasOwnProperty("voicechat")) {
        const networkValidation = networkControl(req.body.voicechat);
        if (networkValidation) return res.code(400).send(networkValidation);
    }

    if (
        req.body.worldcode != null &&
        (typeof req.body.worldcode !== "string" || req.body.worldcode.length < 9 || req.body.worldcode.length > 40)
    ) return res.code(400).send("worldcode must be a string between 9 and 40 characters");

    const oldSession = sessions.get(req.body.code);
    if (oldSession) {
        if (oldSession.ip === req.ip) oldSession.end(true);
        else req.body.code = null;
    }

    if (activeSessionsByIp.get(req.ip) >= config.MAX_ACTIVE_SESSIONS_PER_IP) {
        return res.code(429).send("Too many active sessions from your IP");
    }

    if (codeCheck(req.body.code)) {
        let generatedCode = null;
        for (let i = 0; i < 10; i++) {//Eğer sabit kod seçili değilse code bilgisi iletilmicek
            const bytes = randomBytes(12);
            let code = "";

            for (let i = 0; i < bytes.length; i++) {
                code += ABC[bytes[i] % ABC.length];
            }
            if (!sessions.has(code)) {
                generatedCode = code;
                break;
            }
        }
        if (!generatedCode) return res.code(500).send("Failed to generate unique session code");
        req.body.code = generatedCode;
    }

    const sessionCode = req.body.code;
    const state = { alive: true, ip: req.ip };
    const session = {
        ip: req.ip,
        host: req.body.network,
        voiceHost: req.body.voicechat || null,
        relay: null,
        relayWaiters: [],
        write: res.raw.write.bind(res.raw),
        worldcode: req.body.worldcode || null,
        end: endSession
    };
    sessions.set(sessionCode, session);
    changeActiveSessionCount(req.ip, 1);

    function endSession(disconnect = false) {
        if (state.alive === false) return;
        console.slientlog(`[${new Date().toISOString()}] Session closed from IP: ${req.ip} with code: ${sessionCode}`);
        state.alive = false;//SessionWaiters silinmesi için alive false yapıyoz
        sessions.delete(sessionCode);
        changeActiveSessionCount(req.ip, -1);
        if (disconnect) res?.raw.end();
    }

    if (config.MAX_SESSION_TIME > 0) SessionWaiters.push({
        time: Date.now() + config.MAX_SESSION_TIME,
        end: endSession,
        state
    });

    console.slientlog(`[${new Date().toISOString()}] Session create request from IP: ${req.ip} with code: ${sessionCode} | UA: ${req.headers['user-agent'] || '-'} | Ray: ${req.headers['cf-ray'] || '-'}`);

    eventStream(res, true);
    res.raw.write(eventMessage("session-created", { code: sessionCode, relayRequired: req.body.network == null || req.body.network[0] === "ipv6" }));
    res.raw.once("close", endSession);
})

app.post("/voicechat-update", async (req, res) => {
    req.ip = req.headers["cf-connecting-ip"] || req.ip;
    if (codeCheck(req.body.code)) return res.code(400).send("Invalid session code");
    const networkValidation = networkControl(req.body.voicechat);
    if (networkValidation) return res.code(400).send(networkValidation);
    const session = sessions.get(req.body.code);
    if (!session) return res.code(404).send("Session not found");
    session.write(eventMessage("voicechat-updated", { voiceHost: req.body.voicechat }));
    res.send({ ok: true });
});

if (config.BEDROCK_SERVERS && config.BEDROCK_SERVERS.length > 0) {
    app.post("/bedrock-request", async (req, res) => {
        if (codeCheck(req.body.code)) return res.code(400).send("Invalid session code");
        const session = sessions.get(req.body.code);
        if (!session) return res.code(404).send("Session not found");
        if (session.bedrockServer) return res.code(409).send("Bedrock server already assigned for this session");
        req.ip = req.headers["cf-connecting-ip"] || req.ip;
        if (req.ip !== session.ip) return res.code(403).send("Only host can request Bedrock relay");

        const server = config.BEDROCK_SERVERS[bedrockLatestServer % config.BEDROCK_SERVERS.length];
        bedrockLatestServer++;

        try {
            const hostip = session.host?.[0] === 'ipv4' ? session.host[1] : req.ip;
            const nethernet = Boolean(req.body.nethernet);
            const response = await fetch(`${server}/create-session`, {
                method: 'POST',
                headers: {
                    authorization: `Bearer ${process.env.BEDROCK_PASSWORD}`,
                    'content-type': 'application/json'
                },
                body: JSON.stringify({ hostip, nethernet })
            });
            const data = await response.json();
            if (!response.ok) {
                console.slientlog(`[${new Date().toISOString()}] bedrock-request failed for session code: ${data.error}`);
                return res.send({ ok: false });
            }
            console.slientlog(`[${new Date().toISOString()}] bedrock-request successful for session code: ${req.body.code} | Bedrock server: ${data.ip}:${data.port} | Mode: ${nethernet ? 'nethernet' : 'raknet'} | Bedrock token: ${data.token}`);

            session.bedrockServer = server;
            return res.send({ ok: true, bedrockServer: data.ip, bedrockPort: data.port, bedrockToken: data.token });
        } catch (error) {
            console.slientlog(`[${new Date().toISOString()}] bedrock connection failed ${error.message}`);
            return res.send({ ok: false });
        }
    });
} else app.post("/bedrock-request", (req, res) => {
    return res.send({ ok: false });
});

app.post("/session-join", async (req, res) => {
    if (req.body.network != null) {
        const networkValidation = networkControl(req.body.network);
        if (networkValidation) return res.code(400).send(networkValidation);
    }
    if (req.body.tunnelToken != null && !Number.isInteger(req.body.tunnelToken)) return res.code(400).send("tunnelToken must be an integer");
    req.ip = req.headers["cf-connecting-ip"] || req.ip;

    if (codeCheck(req.body.code)) return res.code(400).send("Invalid session code");
    const session = sessions.get(req.body.code);
    if (!session) return res.code(404).send("Session not found");

    session.write(eventMessage("session-joined", {//Hosta joinerin datası iletilir
        host: req.body.network ?? null,
        tunnelToken: req.body.tunnelToken ?? null,
    }));

    res.send({//Joinere hostun datası iletilir
        host: session.host,
        relay: session.relay,
        voiceHost: session.voiceHost,
        worldcode: session.worldcode || null
    });
});

app.post("/relay-request", async (req, res) => {
    req.ip = req.headers["cf-connecting-ip"] || req.ip;
    if (codeCheck(req.body.code)) return res.code(400).send("Invalid session code");
    const session = sessions.get(req.body.code);
    if (!session) return res.code(404).send("Session not found");
    if (req.body.bedrock) {
        if (req.ip !== session.ip || !session.bedrockServer) return res.code(403).send("Only host with Bedrock can request TURN");
        session.bedrockTurn ??= await getTurnCredentials(`bedrock-${randomBytes(8).toString("hex")}`);
        return session.bedrockTurn ? res.send({ ok: true, relay: session.bedrockTurn }) : res.code(502).send("TURN credentials unavailable");
    }
    if (activeSessionsByIp.get(req.ip) >= config.MAX_ACTIVE_SESSIONS_PER_IP) return res.code(429).send("Too many active sessions from your IP");
    if (session.relay?.network) {
        eventStream(res);
        return res.raw.end(eventMessage("relay-accepted", session));
    }
    if (!session.relay) {
        const RelayId = randomBytes(16).toString("hex");
        console.slientlog(`[${new Date().toISOString()}] Relay request from IP: ${req.ip} with code: ${req.body.code} | UA: ${req.headers['user-agent'] || '-'} | Ray: ${req.headers['cf-ray'] || '-'} | RelayId: ${RelayId}`);
        const turnCredentials = await getTurnCredentials(RelayId);
        if (!turnCredentials) return res.code(502).send("TURN credentials unavailable");
        session.write(eventMessage("relay-assigned", turnCredentials));
        session.relay = turnCredentials;
    }
    eventStream(res);
    const state = { alive: true, ip: req.ip };
    function writeandClose(data) {
        if (state.alive === false) return;
        state.alive = false;
        if (!res.raw.destroyed && !res.raw.writableEnded && data) res.raw.write(data);
        const index = session.relayWaiters.indexOf(writeandClose);
        if (index !== -1) session.relayWaiters.splice(index, 1);
        changeActiveSessionCount(req.ip, -1);
        res.raw.end();
    }
    RelayWaiters.push({ time: Date.now() + 20000, write: writeandClose, state });//20sn ttl
    changeActiveSessionCount(req.ip, 1);
    session.relayWaiters.push(writeandClose);
    res.raw.once("close", () => writeandClose(""));
});

app.post("/relay-accept", async (req, res) => {
    if (codeCheck(req.body.code)) return res.code(400).send("Invalid session code");
    if (req.body.network != null) {
        const networkValidation = networkControl(req.body.network);
        if (networkValidation) return res.code(400).send(networkValidation);
    }

    const session = sessions.get(req.body.code);
    if (!session) return res.code(404).send("Session not found");//server dicek açtım ben yeni ip bu
    if (!session.relay) return res.code(409).send("Relay has not been requested");
    session.relay.network = req.body.network;
    session.relayWaiters.slice().forEach(write => write(eventMessage("relay-accepted", session)));
    session.relayWaiters.length = 0;
    res.send({ ok: true });
});

let logCount = 1;
setInterval(() => {//gc
    const now = Date.now();
    if (bedrockLatestServer > 1000000) bedrockLatestServer = 0;

    if (config.SSE_KEEPALIVE_INTERVAL > 0 && now >= nextSseKeepAlive) {
        sessions.forEach(session => session.write(": keepalive\n\n"));
        nextSseKeepAlive = now + config.SSE_KEEPALIVE_INTERVAL;
    }

    for (let i = RelayWaiters.length - 1; i >= 0; i--) {
        const waiter = RelayWaiters[i];
        if (waiter.state.alive === false || waiter.time < now) {
            if (waiter.state.alive != false) waiter.write(eventMessage("relay-timeout", { message: "Relay request timed out" }));
            RelayWaiters.splice(i, 1);
        }
    }
    for (let i = SessionWaiters.length - 1; i >= 0; i--) {
        const waiter = SessionWaiters[i];
        if (waiter.state.alive === false || waiter.time < now) {
            if (waiter.state.alive !== false) waiter.end(true);
            SessionWaiters.splice(i, 1);
        }
    }
    activeSessionsByIp.forEach((count, ip) => {
        if (count <= 0) {
            activeSessionsByIp.delete(ip);
        }
    });

    logCount--;
    if (logCount === 0) {
        const relayUsers = sessions.size > 2000 ? "n/a" : [...sessions.values()].filter(session => session.relay).length;
        console.log(`[${new Date().toISOString()}] Waiters: ${RelayWaiters.length}, Active sessions: ${SessionWaiters.length}, Relay users: ${relayUsers}, Active sessions by IP: ${activeSessionsByIp.size}`);
        logCount = 6;
    }
}, 10 * 1000)

app.addHook("onResponse", (request, reply, done) => {
    const ip = request.headers["cf-connecting-ip"] || request.ip;
    const ua = request.headers["user-agent"] || "-";
    const ray = request.headers["cf-ray"] || "-";
    const code = typeof request.body?.code === "string" ? ` | Code: ${request.body.code}` : "";
    console.slientlog(`[${new Date().toISOString()}] ${request.method} ${request.url} - ${reply.statusCode} | IP: ${ip}${code} | UA: ${ua} | Ray: ${ray}`);
    done();
});

app.listen({ host: '0.0.0.0', port: process.env.PORT || 3000 }, (err, address) => {
    if (err) console.error(err);
    console.log(`[${new Date().toISOString()}] Server is running at ${address}`);
});