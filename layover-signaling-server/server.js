"use strict";

const http = require("http");
const fs = require("fs");
const fsp = fs.promises;
const path = require("path");
const crypto = require("crypto");
const express = require("express");
const { WebSocketServer, WebSocket } = require("ws");
const { MongoClient } = require("mongodb");
const jwt = require("jsonwebtoken");
let nodemailer = null;
try {
  nodemailer = require("nodemailer");
} catch {
  nodemailer = null;
}

// ---------------------------------------------------------------------------
// Configuration
// ---------------------------------------------------------------------------
const HOST = process.env.HOST || "0.0.0.0";
const PORT = Number(process.env.PORT || 8095);
const MONGO_URI = process.env.MONGO_URI || "mongodb://127.0.0.1:27017";
const MONGO_DB = process.env.MONGO_DB || "layover";
const MEDIA_ROOT = process.env.MEDIA_ROOT || "/home/balaji/layover-media";
const JWT_SECRET = process.env.JWT_SECRET || "layover-dev-jwt-secret-change-me";
const JWT_EXPIRES_IN = "30d";
const WS_HEARTBEAT_INTERVAL_MS = 25_000;
const PENDING_ENVELOPE_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 days
const OTP_TTL_MS = 10 * 60 * 1000; // 10 minutes
const SMTP_HOST = (process.env.SMTP_HOST || "").trim();
const SMTP_PORT = Number(process.env.SMTP_PORT || 587);
const SMTP_USER = (process.env.SMTP_USER || "").trim();
const SMTP_PASS = process.env.SMTP_PASS || "";
const SMTP_FROM = (process.env.SMTP_FROM || SMTP_USER).trim();

const ONLINE_ID_REGEX = /^[A-Za-z0-9_-]{4,32}$/;
const EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const OTP_REGEX = /^\d{6}$/;

let smtpTransporter = null;
function getSmtpTransporter() {
  if (!SMTP_HOST || !SMTP_USER || !SMTP_PASS || !nodemailer) {
    return null;
  }
  if (!smtpTransporter) {
    smtpTransporter = nodemailer.createTransport({
      host: SMTP_HOST,
      port: SMTP_PORT,
      secure: SMTP_PORT === 465,
      auth: {
        user: SMTP_USER,
        pass: SMTP_PASS,
      },
    });
  }
  return smtpTransporter;
}

// ---------------------------------------------------------------------------
// MongoDB State
// ---------------------------------------------------------------------------
let mongoClient = null;
let db = null;
let usersCol = null;
let emailOtpsCol = null;
let pendingEnvelopesCol = null;
let chatBackupsCol = null;
let mediaMetaCol = null;
let mongoConnected = false;

async function connectMongo() {
  try {
    mongoClient = new MongoClient(MONGO_URI, {
      serverSelectionTimeoutMS: 5000,
    });
    await mongoClient.connect();
    db = mongoClient.db(MONGO_DB);
    usersCol = db.collection("users");
    emailOtpsCol = db.collection("email_otps");
    pendingEnvelopesCol = db.collection("pending_envelopes");
    chatBackupsCol = db.collection("chat_backups");
    mediaMetaCol = db.collection("media_meta");

    await Promise.all([
      usersCol.createIndex({ onlineId: 1 }, { unique: true }),
      usersCol.createIndex({ email: 1 }, { unique: true, sparse: true }),
      emailOtpsCol.createIndex({ expiresAt: 1 }, { expireAfterSeconds: 0 }),
      emailOtpsCol.createIndex({ email: 1, purpose: 1 }),
      pendingEnvelopesCol.createIndex({ expiresAt: 1 }, { expireAfterSeconds: 0 }),
      pendingEnvelopesCol.createIndex({ toOnlineId: 1, createdAt: 1 }),
      chatBackupsCol.createIndex({ onlineId: 1 }, { unique: true }),
      mediaMetaCol.createIndex({ onlineId: 1, fileId: 1 }, { unique: true }),
    ]);

    mongoConnected = true;
    console.log(`[mongo] Connected to ${MONGO_URI}/${MONGO_DB}`);

    mongoClient.on("close", () => {
      mongoConnected = false;
      console.warn("[mongo] Connection closed");
    });
    mongoClient.on("topologyClosed", () => {
      mongoConnected = false;
    });
  } catch (err) {
    mongoConnected = false;
    console.error("[mongo] Initial connection failed:", err.message);
  }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------
function sanitizeSegment(raw) {
  if (typeof raw !== "string") return "";
  return raw.trim().replace(/[^a-zA-Z0-9_-]/g, "");
}

function resolveSafeMediaPath(onlineId, fileId) {
  const safeOnlineId = sanitizeSegment(onlineId);
  const safeFileId = sanitizeSegment(fileId);
  if (!safeOnlineId || !safeFileId) {
    return null;
  }
  const rootResolved = path.resolve(MEDIA_ROOT);
  const userDir = path.resolve(rootResolved, safeOnlineId);
  const filePath = path.resolve(userDir, `${safeFileId}.enc`);
  if (
    !userDir.startsWith(rootResolved + path.sep) ||
    !filePath.startsWith(userDir + path.sep)
  ) {
    return null;
  }
  return { safeOnlineId, safeFileId, userDir, filePath };
}

function resolveSafeAvatarPath(onlineId) {
  const safeOnlineId = sanitizeSegment(onlineId).toLowerCase();
  if (!safeOnlineId) {
    return null;
  }
  const rootResolved = path.resolve(MEDIA_ROOT);
  const avatarsDir = path.resolve(rootResolved, "avatars");
  const filePath = path.resolve(avatarsDir, `${safeOnlineId}.jpg`);
  if (
    !avatarsDir.startsWith(rootResolved + path.sep) ||
    !filePath.startsWith(avatarsDir + path.sep)
  ) {
    return null;
  }
  return { safeOnlineId, avatarsDir, filePath };
}

function resolveSafeRelayPath(transferId) {
  const safeTransferId = sanitizeSegment(transferId);
  if (!safeTransferId) {
    return null;
  }
  const rootResolved = path.resolve(MEDIA_ROOT);
  const relayDir = path.resolve(rootResolved, "relay");
  const filePath = path.resolve(relayDir, `${safeTransferId}.enc`);
  if (
    !relayDir.startsWith(rootResolved + path.sep) ||
    !filePath.startsWith(relayDir + path.sep)
  ) {
    return null;
  }
  return { safeTransferId, relayDir, filePath };
}

function normalizeEmail(raw) {
  if (typeof raw !== "string") return "";
  return raw.trim().toLowerCase();
}

function isValidEmail(email) {
  return Boolean(email && email.length <= 254 && EMAIL_REGEX.test(email));
}

function maskEmail(email) {
  const clean = normalizeEmail(email);
  const atIdx = clean.indexOf("@");
  if (atIdx <= 0 || atIdx >= clean.length - 1) return "***";
  const local = clean.slice(0, atIdx);
  const domain = clean.slice(atIdx + 1);
  const maskedLocal =
    local.length <= 2
      ? `${local[0]}***`
      : `${local.slice(0, 2)}***${local.slice(-1)}`;
  return `${maskedLocal}@${domain}`;
}

function generateSixDigitOtp() {
  return String(crypto.randomInt(0, 1_000_000)).padStart(6, "0");
}

function hashOtpCode(email, purpose, code) {
  return crypto
    .createHash("sha256")
    .update(`${normalizeEmail(email)}|${purpose}|${String(code).trim()}`)
    .digest("hex");
}

function otpHashesMatch(expectedHex, actualHex) {
  if (typeof expectedHex !== "string" || typeof actualHex !== "string") {
    return false;
  }
  const a = Buffer.from(expectedHex, "utf8");
  const b = Buffer.from(actualHex, "utf8");
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

async function sendOtpEmail({ email, purpose, code }) {
  const transporter = getSmtpTransporter();
  if (!transporter) {
    console.log(
      `[AUTH OTP FALLBACK] purpose=${purpose} email=${email} code=${code}`
    );
    return;
  }
  const subject =
    purpose === "signup"
      ? "Your Layover Sign Up Verification Code"
      : "Your Layover Login Verification Code";
  const text = `Your Layover verification code is ${code}. It expires in 10 minutes.`;
  const html = `<p>Your Layover verification code is <strong>${code}</strong>.</p><p>This code expires in 10 minutes.</p>`;
  await transporter.sendMail({
    from: SMTP_FROM || SMTP_USER,
    to: email,
    subject,
    text,
    html,
  });
}

async function issueAndSendOtp(email, purpose) {
  const code = generateSixDigitOtp();
  const codeHash = hashOtpCode(email, purpose, code);
  const now = new Date();
  const expiresAt = new Date(now.getTime() + OTP_TTL_MS);

  await emailOtpsCol.deleteMany({ email, purpose });
  await emailOtpsCol.insertOne({
    email,
    purpose,
    codeHash,
    expiresAt,
    createdAt: now,
  });
  await sendOtpEmail({ email, purpose, code });
}

async function verifyAndConsumeOtp(email, purpose, otp) {
  if (!OTP_REGEX.test(otp)) {
    return false;
  }
  const otpDoc = await emailOtpsCol.findOne(
    { email, purpose },
    { sort: { createdAt: -1 } }
  );
  if (!otpDoc || !otpDoc.expiresAt || otpDoc.expiresAt.getTime() <= Date.now()) {
    return false;
  }
  const candidateHash = hashOtpCode(email, purpose, otp);
  if (!otpHashesMatch(otpDoc.codeHash, candidateHash)) {
    return false;
  }
  await emailOtpsCol.deleteMany({ email, purpose });
  return true;
}

async function findUserByIdentifier(rawIdentifier) {
  const clean = typeof rawIdentifier === "string" ? rawIdentifier.trim() : "";
  if (!clean) return null;
  const lowered = clean.toLowerCase();
  if (clean.includes("@")) {
    return usersCol.findOne({ email: lowered });
  }
  let userDoc = await usersCol.findOne({ onlineId: clean });
  if (!userDoc) {
    userDoc = await usersCol.findOne({ onlineIdLower: lowered });
  }
  if (!userDoc) {
    userDoc = await usersCol.findOne({ onlineId: clean.toUpperCase() });
  }
  return userDoc;
}

function serializeUser(doc, { includeBackupKey = false } = {}) {
  const base = {
    onlineId: doc.onlineId,
    username: doc.username,
    email: doc.email ?? null,
    emailVerified: Boolean(doc.emailVerified),
    age: doc.age ?? null,
    gender: doc.gender ?? null,
    onlinePublicKey: doc.onlinePublicKey ?? null,
    avatarUpdatedAt: doc.avatarUpdatedAt ?? null,
    createdAt: doc.createdAt ?? null,
    updatedAt: doc.updatedAt ?? null,
  };
  if (includeBackupKey) {
    base.backupKeyB64 = doc.backupKeyB64 ?? null;
  }
  return base;
}

function signAuthToken(userDoc, sessionId) {
  return jwt.sign(
    {
      sub: userDoc.onlineId,
      onlineId: userDoc.onlineId,
      username: userDoc.username,
      sessionId,
    },
    JWT_SECRET,
    { expiresIn: JWT_EXPIRES_IN }
  );
}

function requireMongo(req, res, next) {
  if (!mongoConnected || !usersCol || !emailOtpsCol || !chatBackupsCol || !mediaMetaCol) {
    if (req.path && req.path.startsWith("/api/auth")) {
      console.warn(`[AUTH] ${req.method} ${req.path} status=503 reason=DATABASE_UNAVAILABLE`);
    }
    return res.status(503).json({ error: "DATABASE_UNAVAILABLE" });
  }
  return next();
}

async function requireAuth(req, res, next) {
  const authHeader = req.headers.authorization || "";
  const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
  if (!match) {
    return res.status(401).json({ error: "UNAUTHORIZED" });
  }
  let decoded;
  try {
    decoded = jwt.verify(match[1], JWT_SECRET);
  } catch {
    return res.status(401).json({ error: "UNAUTHORIZED" });
  }

  const onlineId =
    typeof decoded.onlineId === "string" && decoded.onlineId.trim()
      ? decoded.onlineId.trim()
      : typeof decoded.sub === "string" && decoded.sub.trim()
        ? decoded.sub.trim()
        : "";
  const sessionId =
    typeof decoded.sessionId === "string" && decoded.sessionId.trim()
      ? decoded.sessionId.trim()
      : "";
  if (!onlineId || !sessionId) {
    return res.status(401).json({ error: "SESSION_EXPIRED" });
  }

  if (!mongoConnected || !usersCol) {
    return res.status(503).json({ error: "DATABASE_UNAVAILABLE" });
  }

  try {
    const userDoc = await usersCol.findOne(
      { onlineId },
      { projection: { activeSessionId: 1, activeDeviceId: 1 } }
    );
    if (!userDoc || !userDoc.activeSessionId || userDoc.activeSessionId !== sessionId) {
      return res.status(401).json({ error: "SESSION_EXPIRED" });
    }
    req.onlineId = onlineId;
    req.sessionId = sessionId;
    req.authPayload = decoded;
    return next();
  } catch (err) {
    console.error("[auth] requireAuth session lookup failed:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
}

function generateRandomOnlineId() {
  return crypto.randomBytes(6).toString("hex").toUpperCase();
}

// ---------------------------------------------------------------------------
// Active WebSocket Clients Registry (normalized lowercase key -> WebSocket)
// ---------------------------------------------------------------------------
const clientsByKey = new Map();

function normalizeWsKey(raw) {
  if (typeof raw !== "string") return "";
  return raw.trim().toLowerCase();
}

function isPeerConnectedOnWs(onlineId) {
  const norm = normalizeWsKey(onlineId);
  if (!norm) return false;
  const ws = clientsByKey.get(norm);
  return Boolean(ws && ws.readyState === WebSocket.OPEN);
}

function sendJsonSafe(ws, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  try {
    ws.send(JSON.stringify(payload));
    return true;
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------------------
// Express App & REST Endpoints
// ---------------------------------------------------------------------------
const app = express();

// Health endpoints
function healthHandler(_req, res) {
  res.json({
    status: "ok",
    service: "layover-signaling",
    connectedClients: clientsByKey.size,
    mongoConnected,
  });
}

app.get("/", healthHandler);
app.get("/health", healthHandler);

// JSON parser for standard REST routes (25mb limit for encrypted chat backups)
const jsonParser = express.json({ limit: "25mb" });

// Raw binary parser for encrypted media uploads (15mb limit)
const rawMediaParser = express.raw({
  type: "application/octet-stream",
  limit: "15mb",
});

// Raw binary parser for avatar uploads (2mb limit)
const rawAvatarParser = express.raw({
  type: ["application/octet-stream", "image/jpeg"],
  limit: "2mb",
});

// Raw binary parser for encrypted online photo relay uploads (5mb limit)
const rawRelayParser = express.raw({
  type: "application/octet-stream",
  limit: "5mb",
});

// GET /api/auth/generate-id
app.get("/api/auth/generate-id", requireMongo, async (_req, res) => {
  try {
    for (let attempt = 0; attempt < 10; attempt += 1) {
      const candidate = generateRandomOnlineId();
      const existing = await usersCol.findOne(
        { onlineId: candidate },
        { projection: { _id: 1 } }
      );
      if (!existing) {
        return res.json({ onlineId: candidate });
      }
    }
    return res.status(503).json({ error: "ID_GENERATION_FAILED" });
  } catch (err) {
    console.error("[api] generate-id error:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// GET /api/auth/check-id/:onlineId
app.get("/api/auth/check-id/:onlineId", async (req, res) => {
  const rawId =
    typeof req.params.onlineId === "string" ? req.params.onlineId.trim() : "";
  try {
    if (!rawId || !/^[A-Za-z0-9_-]{4,32}$/.test(rawId)) {
      console.warn(
        `[AUTH check-id] onlineId=${rawId || "<empty>"} available=false status=400 reason=INVALID_ONLINE_ID`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID", available: false });
    }
    if (!mongoConnected || !usersCol) {
      console.warn(
        `[AUTH check-id] onlineId=${rawId} available=false status=503 reason=DATABASE_UNAVAILABLE`
      );
      return res.status(503).json({ error: "DATABASE_UNAVAILABLE" });
    }

    const exists = await usersCol.findOne(
      {
        $or: [
          { onlineId: rawId },
          { onlineId: rawId.toUpperCase() },
          { onlineIdLower: rawId.toLowerCase() },
        ],
      },
      { projection: { _id: 1 } }
    );
    const available = !exists;
    console.log(`[AUTH check-id] onlineId=${rawId} available=${available}`);
    return res.status(200).json({
      onlineId: rawId,
      available,
    });
  } catch (err) {
    console.error(
      `[AUTH check-id] onlineId=${rawId || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/signup/request-otp
app.post("/api/auth/signup/request-otp", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const onlineId = typeof body.onlineId === "string" ? body.onlineId.trim() : "";
  const username = typeof body.username === "string" ? body.username.trim() : "";
  const email = normalizeEmail(body.email);
  const age =
    body.age !== undefined && body.age !== null && body.age !== ""
      ? Number(body.age)
      : null;
  const gender =
    typeof body.gender === "string" && body.gender.trim()
      ? body.gender.trim()
      : null;
  try {
    if (!onlineId || !ONLINE_ID_REGEX.test(onlineId)) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId || "<empty>"} email=${email || "<empty>"} status=400 reason=INVALID_ONLINE_ID`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }
    if (!username) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email || "<empty>"} status=400 reason=INVALID_USERNAME`
      );
      return res.status(400).json({ error: "INVALID_USERNAME" });
    }
    if (!isValidEmail(email)) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email || "<empty>"} status=400 reason=INVALID_EMAIL`
      );
      return res.status(400).json({ error: "INVALID_EMAIL" });
    }
    if (age === null || !Number.isFinite(age) || age < 13 || age > 120) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email} status=400 reason=INVALID_AGE`
      );
      return res.status(400).json({ error: "INVALID_AGE" });
    }
    if (!gender) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email} status=400 reason=INVALID_GENDER`
      );
      return res.status(400).json({ error: "INVALID_GENDER" });
    }

    const existingOnlineId = await usersCol.findOne(
      {
        $or: [
          { onlineId },
          { onlineId: onlineId.toUpperCase() },
          { onlineIdLower: onlineId.toLowerCase() },
        ],
      },
      { projection: { _id: 1 } }
    );
    if (existingOnlineId) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email} status=409 reason=ONLINE_ID_TAKEN`
      );
      return res.status(409).json({ error: "ONLINE_ID_TAKEN" });
    }

    const existingEmail = await usersCol.findOne(
      { email },
      { projection: { _id: 1 } }
    );
    if (existingEmail) {
      console.warn(
        `[AUTH signup/request-otp] onlineId=${onlineId} email=${email} status=409 reason=EMAIL_ALREADY_IN_USE`
      );
      return res.status(409).json({ error: "EMAIL_ALREADY_IN_USE" });
    }

    await issueAndSendOtp(email, "signup");
    console.log(
      `[AUTH signup/request-otp] onlineId=${onlineId} email=${email} status=200 reason=OK`
    );
    return res.status(200).json({ ok: true, email });
  } catch (err) {
    console.error(
      `[AUTH signup/request-otp] onlineId=${onlineId || "<empty>"} email=${email || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/signup/verify-otp
app.post("/api/auth/signup/verify-otp", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const onlineId = typeof body.onlineId === "string" ? body.onlineId.trim() : "";
  const username = typeof body.username === "string" ? body.username.trim() : "";
  const email = normalizeEmail(body.email);
  const otp = typeof body.otp === "string" ? body.otp.trim() : "";
  const age =
    body.age !== undefined && body.age !== null && body.age !== ""
      ? Number(body.age)
      : null;
  const gender =
    typeof body.gender === "string" && body.gender.trim()
      ? body.gender.trim()
      : null;
  const deviceId =
    typeof body.deviceId === "string" && body.deviceId.trim()
      ? body.deviceId.trim()
      : null;
  const onlinePublicKey =
    typeof body.onlinePublicKey === "string" && body.onlinePublicKey.trim()
      ? body.onlinePublicKey.trim()
      : null;
  const backupKeyB64 =
    typeof body.backupKeyB64 === "string" && body.backupKeyB64.trim()
      ? body.backupKeyB64.trim()
      : null;
  try {
    if (!onlineId || !ONLINE_ID_REGEX.test(onlineId)) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId || "<empty>"} email=${email || "<empty>"} status=400 reason=INVALID_ONLINE_ID`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }
    if (!username) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email || "<empty>"} status=400 reason=INVALID_USERNAME`
      );
      return res.status(400).json({ error: "INVALID_USERNAME" });
    }
    if (!isValidEmail(email)) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email || "<empty>"} status=400 reason=INVALID_EMAIL`
      );
      return res.status(400).json({ error: "INVALID_EMAIL" });
    }
    if (age === null || !Number.isFinite(age) || age < 13 || age > 120) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=400 reason=INVALID_AGE`
      );
      return res.status(400).json({ error: "INVALID_AGE" });
    }
    if (!gender) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=400 reason=INVALID_GENDER`
      );
      return res.status(400).json({ error: "INVALID_GENDER" });
    }

    const otpValid = await verifyAndConsumeOtp(email, "signup", otp);
    if (!otpValid) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=400 reason=INVALID_OR_EXPIRED_OTP`
      );
      return res.status(400).json({ error: "INVALID_OR_EXPIRED_OTP" });
    }

    const existingOnlineId = await usersCol.findOne(
      {
        $or: [
          { onlineId },
          { onlineId: onlineId.toUpperCase() },
          { onlineIdLower: onlineId.toLowerCase() },
        ],
      },
      { projection: { _id: 1 } }
    );
    if (existingOnlineId) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=409 reason=ONLINE_ID_TAKEN`
      );
      return res.status(409).json({ error: "ONLINE_ID_TAKEN" });
    }

    const existingEmail = await usersCol.findOne(
      { email },
      { projection: { _id: 1 } }
    );
    if (existingEmail) {
      console.warn(
        `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=409 reason=EMAIL_ALREADY_IN_USE`
      );
      return res.status(409).json({ error: "EMAIL_ALREADY_IN_USE" });
    }

    const sessionId = crypto.randomUUID();
    const now = new Date();
    const userDoc = {
      onlineId,
      onlineIdLower: onlineId.toLowerCase(),
      username,
      usernameLower: username.toLowerCase(),
      email,
      emailVerified: true,
      age: Math.trunc(age),
      gender,
      onlinePublicKey,
      backupKeyB64,
      activeSessionId: sessionId,
      activeDeviceId: deviceId,
      createdAt: now,
      updatedAt: now,
    };

    try {
      await usersCol.insertOne(userDoc);
    } catch (insertErr) {
      if (insertErr && insertErr.code === 11000) {
        const keyPattern = insertErr.keyPattern || {};
        const conflictCode = keyPattern.email ? "EMAIL_ALREADY_IN_USE" : "ONLINE_ID_TAKEN";
        console.warn(
          `[AUTH signup/verify-otp] onlineId=${onlineId} email=${email} status=409 reason=${conflictCode}`
        );
        return res.status(409).json({ error: conflictCode });
      }
      throw insertErr;
    }

    const token = signAuthToken(userDoc, sessionId);
    console.log(
      `[AUTH signup/verify-otp] onlineId=${onlineId} username=${username} email=${email} status=201 reason=OK`
    );
    return res.status(201).json({
      token,
      user: serializeUser(userDoc, { includeBackupKey: true }),
    });
  } catch (err) {
    console.error(
      `[AUTH signup/verify-otp] onlineId=${onlineId || "<empty>"} email=${email || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/login/request-otp
app.post("/api/auth/login/request-otp", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const identifier =
    typeof body.identifier === "string" && body.identifier.trim()
      ? body.identifier.trim()
      : typeof body.onlineId === "string" && body.onlineId.trim()
        ? body.onlineId.trim()
        : typeof body.email === "string" && body.email.trim()
          ? body.email.trim()
          : "";
  const deviceId =
    typeof body.deviceId === "string" && body.deviceId.trim()
      ? body.deviceId.trim()
      : null;
  try {
    if (!identifier) {
      console.warn(
        `[AUTH login/request-otp] identifier=<empty> status=400 reason=MISSING_IDENTIFIER`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }

    const userDoc = await findUserByIdentifier(identifier);
    if (!userDoc) {
      console.warn(
        `[AUTH login/request-otp] identifier=${identifier} status=404 reason=USER_NOT_FOUND`
      );
      return res.status(404).json({ error: "USER_NOT_FOUND" });
    }

    if (!userDoc.email || !isValidEmail(userDoc.email)) {
      console.warn(
        `[AUTH login/request-otp] onlineId=${userDoc.onlineId} status=400 reason=EMAIL_NOT_CONFIGURED`
      );
      return res.status(400).json({ error: "EMAIL_NOT_CONFIGURED" });
    }

    if (
      userDoc.activeSessionId &&
      (!deviceId || userDoc.activeDeviceId !== deviceId)
    ) {
      console.warn(
        `[AUTH login/request-otp] onlineId=${userDoc.onlineId} status=409 reason=ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE`
      );
      return res
        .status(409)
        .json({ error: "ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE" });
    }

    await issueAndSendOtp(userDoc.email, "login");
    const maskedEmail = maskEmail(userDoc.email);
    console.log(
      `[AUTH login/request-otp] onlineId=${userDoc.onlineId} maskedEmail=${maskedEmail} status=200 reason=OK`
    );
    return res.status(200).json({ ok: true, maskedEmail });
  } catch (err) {
    console.error(
      `[AUTH login/request-otp] identifier=${identifier || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/login/verify-otp
app.post("/api/auth/login/verify-otp", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const identifier =
    typeof body.identifier === "string" && body.identifier.trim()
      ? body.identifier.trim()
      : typeof body.onlineId === "string" && body.onlineId.trim()
        ? body.onlineId.trim()
        : typeof body.email === "string" && body.email.trim()
          ? body.email.trim()
          : "";
  const otp = typeof body.otp === "string" ? body.otp.trim() : "";
  const deviceId =
    typeof body.deviceId === "string" && body.deviceId.trim()
      ? body.deviceId.trim()
      : null;
  const onlinePublicKey =
    typeof body.onlinePublicKey === "string" && body.onlinePublicKey.trim()
      ? body.onlinePublicKey.trim()
      : null;
  try {
    if (!identifier) {
      console.warn(
        `[AUTH login/verify-otp] identifier=<empty> status=400 reason=MISSING_IDENTIFIER`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }

    let userDoc = await findUserByIdentifier(identifier);
    if (!userDoc) {
      console.warn(
        `[AUTH login/verify-otp] identifier=${identifier} status=404 reason=USER_NOT_FOUND`
      );
      return res.status(404).json({ error: "USER_NOT_FOUND" });
    }

    if (!userDoc.email || !isValidEmail(userDoc.email)) {
      console.warn(
        `[AUTH login/verify-otp] onlineId=${userDoc.onlineId} status=400 reason=EMAIL_NOT_CONFIGURED`
      );
      return res.status(400).json({ error: "EMAIL_NOT_CONFIGURED" });
    }

    if (
      userDoc.activeSessionId &&
      (!deviceId || userDoc.activeDeviceId !== deviceId)
    ) {
      console.warn(
        `[AUTH login/verify-otp] onlineId=${userDoc.onlineId} status=409 reason=ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE`
      );
      return res
        .status(409)
        .json({ error: "ALREADY_LOGGED_IN_ON_ANOTHER_DEVICE" });
    }

    const otpValid = await verifyAndConsumeOtp(userDoc.email, "login", otp);
    if (!otpValid) {
      console.warn(
        `[AUTH login/verify-otp] onlineId=${userDoc.onlineId} status=400 reason=INVALID_OR_EXPIRED_OTP`
      );
      return res.status(400).json({ error: "INVALID_OR_EXPIRED_OTP" });
    }

    const sessionId = crypto.randomUUID();
    const updatedAt = new Date();
    const updateFields = {
      activeSessionId: sessionId,
      activeDeviceId: deviceId,
      emailVerified: true,
      updatedAt,
    };
    if (onlinePublicKey && onlinePublicKey !== userDoc.onlinePublicKey) {
      updateFields.onlinePublicKey = onlinePublicKey;
    }

    await usersCol.updateOne({ _id: userDoc._id }, { $set: updateFields });
    userDoc = { ...userDoc, ...updateFields };

    const token = signAuthToken(userDoc, sessionId);
    console.log(
      `[AUTH login/verify-otp] onlineId=${userDoc.onlineId} status=200 reason=OK`
    );
    return res.status(200).json({
      token,
      user: serializeUser(userDoc, { includeBackupKey: true }),
    });
  } catch (err) {
    console.error(
      `[AUTH login/verify-otp] identifier=${identifier || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/logout
app.post("/api/auth/logout", requireAuth, requireMongo, async (req, res) => {
  try {
    await usersCol.updateOne(
      { onlineId: req.onlineId },
      {
        $set: {
          activeSessionId: null,
          activeDeviceId: null,
          updatedAt: new Date(),
        },
      }
    );

    const normKey = normalizeWsKey(req.onlineId);
    const activeWs = clientsByKey.get(normKey);
    if (activeWs) {
      clientsByKey.delete(normKey);
      try {
        activeWs.close(4001, "Logged out");
      } catch {
        // ignore close errors
      }
    }

    console.log(`[AUTH logout] onlineId=${req.onlineId} status=200 reason=OK`);
    return res.status(200).json({ ok: true });
  } catch (err) {
    console.error(
      `[AUTH logout] onlineId=${req.onlineId || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// GET /api/users/lookup/:onlineId
app.get(
  "/api/users/lookup/:onlineId",
  requireAuth,
  requireMongo,
  async (req, res) => {
    try {
      const rawId =
        typeof req.params.onlineId === "string" ? req.params.onlineId.trim() : "";
      if (!rawId) {
        return res.status(404).json({ error: "USER_NOT_FOUND" });
      }

      let userDoc = await usersCol.findOne({ onlineId: rawId });
      if (!userDoc) {
        userDoc = await usersCol.findOne({ onlineIdLower: rawId.toLowerCase() });
      }
      if (!userDoc) {
        userDoc = await usersCol.findOne({ onlineId: rawId.toUpperCase() });
      }
      if (!userDoc) {
        return res.status(404).json({ error: "USER_NOT_FOUND" });
      }

      return res.json({
        onlineId: userDoc.onlineId,
        username: userDoc.username,
        age: userDoc.age ?? null,
        gender: userDoc.gender ?? null,
        onlinePublicKey: userDoc.onlinePublicKey ?? null,
        avatarUpdatedAt: userDoc.avatarUpdatedAt ?? null,
        isOnline: isPeerConnectedOnWs(userDoc.onlineId),
      });
    } catch (err) {
      console.error("[api] lookup error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// POST /api/users/avatar
app.post(
  "/api/users/avatar",
  requireAuth,
  requireMongo,
  rawAvatarParser,
  async (req, res) => {
    try {
      const resolved = resolveSafeAvatarPath(req.onlineId);
      if (!resolved) {
        return res.status(400).json({ error: "INVALID_ONLINE_ID" });
      }
      if (!Buffer.isBuffer(req.body) || req.body.length === 0) {
        return res.status(400).json({ error: "EMPTY_MEDIA_BODY" });
      }

      await fsp.mkdir(resolved.avatarsDir, { recursive: true });
      const tmpPath = `${resolved.filePath}.tmp.${Date.now()}`;
      await fsp.writeFile(tmpPath, req.body);
      await fsp.rename(tmpPath, resolved.filePath);

      const avatarUpdatedAt = Date.now();
      await usersCol.updateOne(
        {
          $or: [
            { onlineId: req.onlineId },
            { onlineIdLower: req.onlineId.toLowerCase() },
            { onlineId: req.onlineId.toUpperCase() },
          ],
        },
        {
          $set: {
            avatarUpdatedAt,
            updatedAt: new Date(avatarUpdatedAt),
          },
        }
      );

      return res.status(200).json({
        ok: true,
        avatarUpdatedAt,
      });
    } catch (err) {
      console.error("[api] post user avatar error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// GET /api/users/avatar/:onlineId
app.get("/api/users/avatar/:onlineId", requireAuth, async (req, res) => {
  try {
    const resolved = resolveSafeAvatarPath(req.params.onlineId);
    if (!resolved) {
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }

    try {
      await fsp.access(resolved.filePath, fs.constants.R_OK);
    } catch {
      return res.status(404).json({ error: "AVATAR_NOT_FOUND" });
    }

    res.setHeader("Content-Type", "image/jpeg");
    const stream = fs.createReadStream(resolved.filePath);
    stream.on("error", (streamErr) => {
      console.error("[api] read avatar stream error:", streamErr);
      if (!res.headersSent) {
        res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
      } else {
        res.destroy(streamErr);
      }
    });
    return stream.pipe(res);
  } catch (err) {
    console.error("[api] get user avatar error:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/media/relay/:transferId
app.post(
  "/api/media/relay/:transferId",
  requireAuth,
  rawRelayParser,
  async (req, res) => {
    try {
      const resolved = resolveSafeRelayPath(req.params.transferId);
      if (!resolved) {
        return res.status(400).json({ error: "INVALID_TRANSFER_ID" });
      }
      if (!Buffer.isBuffer(req.body) || req.body.length === 0) {
        return res.status(400).json({ error: "EMPTY_MEDIA_BODY" });
      }

      await fsp.mkdir(resolved.relayDir, { recursive: true });
      const tmpPath = `${resolved.filePath}.tmp.${Date.now()}`;
      await fsp.writeFile(tmpPath, req.body);
      await fsp.rename(tmpPath, resolved.filePath);

      return res.status(201).json({
        ok: true,
        transferId: resolved.safeTransferId,
        sizeBytes: req.body.length,
      });
    } catch (err) {
      console.error("[api] post relay media error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// GET /api/media/relay/:transferId
app.get("/api/media/relay/:transferId", requireAuth, async (req, res) => {
  try {
    const resolved = resolveSafeRelayPath(req.params.transferId);
    if (!resolved) {
      return res.status(400).json({ error: "INVALID_TRANSFER_ID" });
    }

    try {
      await fsp.access(resolved.filePath, fs.constants.R_OK);
    } catch {
      return res.status(404).json({ error: "RELAY_MEDIA_NOT_FOUND" });
    }

    res.setHeader("Content-Type", "application/octet-stream");
    const stream = fs.createReadStream(resolved.filePath);
    stream.on("error", (streamErr) => {
      console.error("[api] read relay media stream error:", streamErr);
      if (!res.headersSent) {
        res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
      } else {
        res.destroy(streamErr);
      }
    });
    return stream.pipe(res);
  } catch (err) {
    console.error("[api] get relay media error:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/backup/chats
app.post(
  "/api/backup/chats",
  jsonParser,
  requireAuth,
  requireMongo,
  async (req, res) => {
    try {
      const body = req.body || {};
      const { encryptedPayload, iv, salt, version } = body;

      if (
        typeof encryptedPayload !== "string" ||
        !encryptedPayload ||
        typeof iv !== "string" ||
        !iv ||
        typeof salt !== "string" ||
        !salt
      ) {
        return res.status(400).json({ error: "INVALID_BACKUP_PAYLOAD" });
      }

      const resolvedVersion =
        version !== undefined && version !== null && Number.isFinite(Number(version))
          ? Number(version)
          : 1;
      const updatedAt = new Date();

      await chatBackupsCol.updateOne(
        { onlineId: req.onlineId },
        {
          $set: {
            onlineId: req.onlineId,
            encryptedPayload,
            iv,
            salt,
            version: resolvedVersion,
            updatedAt,
          },
        },
        { upsert: true }
      );

      return res.json({
        ok: true,
        onlineId: req.onlineId,
        version: resolvedVersion,
        updatedAt,
      });
    } catch (err) {
      console.error("[api] post backup chats error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// GET /api/backup/chats
app.get("/api/backup/chats", requireAuth, requireMongo, async (req, res) => {
  try {
    const backup = await chatBackupsCol.findOne({ onlineId: req.onlineId });
    if (!backup) {
      return res.status(404).json({ error: "NO_BACKUP_FOUND" });
    }

    return res.json({
      onlineId: backup.onlineId,
      encryptedPayload: backup.encryptedPayload,
      iv: backup.iv,
      salt: backup.salt,
      version: backup.version ?? 1,
      updatedAt: backup.updatedAt ?? null,
    });
  } catch (err) {
    console.error("[api] get backup chats error:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/backup/media/:fileId
app.post(
  "/api/backup/media/:fileId",
  requireAuth,
  requireMongo,
  rawMediaParser,
  async (req, res) => {
    try {
      const resolved = resolveSafeMediaPath(req.onlineId, req.params.fileId);
      if (!resolved) {
        return res.status(400).json({ error: "INVALID_FILE_ID" });
      }
      if (!Buffer.isBuffer(req.body) || req.body.length === 0) {
        return res.status(400).json({ error: "EMPTY_MEDIA_BODY" });
      }

      await fsp.mkdir(resolved.userDir, { recursive: true });
      const tmpPath = `${resolved.filePath}.tmp.${Date.now()}`;
      await fsp.writeFile(tmpPath, req.body);
      await fsp.rename(tmpPath, resolved.filePath);

      const sha256 = crypto.createHash("sha256").update(req.body).digest("hex");
      const iv =
        typeof req.headers["x-media-iv"] === "string"
          ? req.headers["x-media-iv"].trim()
          : null;
      const salt =
        typeof req.headers["x-media-salt"] === "string"
          ? req.headers["x-media-salt"].trim()
          : null;
      const mimeType =
        typeof req.headers["x-media-mime"] === "string"
          ? req.headers["x-media-mime"].trim()
          : "application/octet-stream";
      const updatedAt = new Date();

      await mediaMetaCol.updateOne(
        { onlineId: resolved.safeOnlineId, fileId: resolved.safeFileId },
        {
          $set: {
            onlineId: resolved.safeOnlineId,
            fileId: resolved.safeFileId,
            sizeBytes: req.body.length,
            sha256,
            iv,
            salt,
            mimeType,
            updatedAt,
          },
        },
        { upsert: true }
      );

      return res.json({
        ok: true,
        fileId: resolved.safeFileId,
        sizeBytes: req.body.length,
        sha256,
        updatedAt,
      });
    } catch (err) {
      console.error("[api] post backup media error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// GET /api/backup/media (list media metadata for authenticated user)
app.get("/api/backup/media", requireAuth, requireMongo, async (req, res) => {
  try {
    const safeOnlineId = sanitizeSegment(req.onlineId);
    if (!safeOnlineId) {
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }
    const items = await mediaMetaCol
      .find({ onlineId: safeOnlineId }, { projection: { _id: 0 } })
      .sort({ updatedAt: -1 })
      .toArray();
    return res.json({ files: items });
  } catch (err) {
    console.error("[api] list backup media error:", err);
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// GET /api/backup/media/:fileId
app.get(
  "/api/backup/media/:fileId",
  requireAuth,
  requireMongo,
  async (req, res) => {
    try {
      const resolved = resolveSafeMediaPath(req.onlineId, req.params.fileId);
      if (!resolved) {
        return res.status(400).json({ error: "INVALID_FILE_ID" });
      }

      try {
        await fsp.access(resolved.filePath, fs.constants.R_OK);
      } catch {
        return res.status(404).json({ error: "MEDIA_NOT_FOUND" });
      }

      const meta = await mediaMetaCol.findOne({
        onlineId: resolved.safeOnlineId,
        fileId: resolved.safeFileId,
      });
      if (meta?.iv) res.setHeader("X-Media-Iv", meta.iv);
      if (meta?.salt) res.setHeader("X-Media-Salt", meta.salt);
      if (meta?.mimeType) res.setHeader("X-Media-Mime", meta.mimeType);
      if (meta?.sha256) res.setHeader("X-Media-Sha256", meta.sha256);

      res.setHeader("Content-Type", "application/octet-stream");
      const stream = fs.createReadStream(resolved.filePath);
      stream.on("error", (streamErr) => {
        console.error("[api] read media stream error:", streamErr);
        if (!res.headersSent) {
          res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
        } else {
          res.destroy(streamErr);
        }
      });
      return stream.pipe(res);
    } catch (err) {
      console.error("[api] get backup media error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// DELETE /api/backup/media/:fileId
app.delete(
  "/api/backup/media/:fileId",
  requireAuth,
  requireMongo,
  async (req, res) => {
    try {
      const resolved = resolveSafeMediaPath(req.onlineId, req.params.fileId);
      if (!resolved) {
        return res.status(400).json({ error: "INVALID_FILE_ID" });
      }

      await fsp.rm(resolved.filePath, { force: true });
      await mediaMetaCol.deleteOne({
        onlineId: resolved.safeOnlineId,
        fileId: resolved.safeFileId,
      });

      return res.json({ ok: true, fileId: resolved.safeFileId });
    } catch (err) {
      console.error("[api] delete backup media error:", err);
      return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
    }
  }
);

// Express error handler (payload too large, malformed JSON, etc.)
app.use((err, _req, res, _next) => {
  if (err && err.type === "entity.too.large") {
    return res.status(413).json({ error: "PAYLOAD_TOO_LARGE" });
  }
  if (err && err.type === "entity.parse.failed") {
    return res.status(400).json({ error: "INVALID_JSON" });
  }
  console.error("[api] Unhandled error:", err);
  return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
});

// ---------------------------------------------------------------------------
// HTTP Server + WebSocket Signaling Relay
// ---------------------------------------------------------------------------
const ONLINE_CHAT_CARRIER_PREFIX = "layover-chat-v1:";
const ONLINE_CHAT_CARRIER_SDP_MID = "layover-chat-v1";

function extractOnlineChatEnvelopeInfo(msg) {
  if (!msg || typeof msg !== "object") {
    return { isChatEnvelope: false, kind: null };
  }
  const type = typeof msg.type === "string" ? msg.type.trim().toUpperCase() : "";
  if (type === "CHAT_RELAY") {
    const kind =
      typeof msg.kind === "string" && msg.kind.trim()
        ? msg.kind.trim().toUpperCase()
        : "CHAT_RELAY";
    return { isChatEnvelope: true, kind };
  }
  if (type === "ICE_CANDIDATE") {
    const nested =
      msg.candidate && typeof msg.candidate === "object" ? msg.candidate : null;
    const sdpMid =
      typeof msg.sdpMid === "string"
        ? msg.sdpMid.trim()
        : nested && typeof nested.sdpMid === "string"
          ? nested.sdpMid.trim()
          : "";
    const candidateStr =
      typeof msg.candidate === "string"
        ? msg.candidate
        : nested && typeof nested.candidate === "string"
          ? nested.candidate
          : "";
    if (
      sdpMid === ONLINE_CHAT_CARRIER_SDP_MID ||
      candidateStr.startsWith(ONLINE_CHAT_CARRIER_PREFIX)
    ) {
      let decodedKind = "CHAT_ENVELOPE";
      if (candidateStr.startsWith(ONLINE_CHAT_CARRIER_PREFIX)) {
        try {
          const b64 = candidateStr.slice(ONLINE_CHAT_CARRIER_PREFIX.length);
          const rawJson = Buffer.from(b64, "base64url").toString("utf8");
          const parsed = JSON.parse(rawJson);
          if (parsed && typeof parsed.kind === "string" && parsed.kind.trim()) {
            decodedKind = parsed.kind.trim().toUpperCase();
          }
        } catch {
          // keep default decodedKind
        }
      }
      return { isChatEnvelope: true, kind: decodedKind };
    }
  }
  return { isChatEnvelope: false, kind: null };
}

async function queueOfflineOnlineChatEnvelope({ toOnlineId, cleanTarget, fromOnlineId, payload, kind }) {
  if (!mongoConnected || !pendingEnvelopesCol) {
    console.warn(
      `[SIGNALING] cannot queue offline OnlineChatEnvelope (DB unavailable) from=${fromOnlineId} to=${cleanTarget} kind=${kind}`
    );
    return;
  }
  try {
    const now = new Date();
    const expiresAt = new Date(now.getTime() + PENDING_ENVELOPE_TTL_MS);
    await pendingEnvelopesCol.insertOne({
      toOnlineId,
      fromOnlineId,
      payload,
      createdAt: now,
      expiresAt,
    });
    console.log(
      `[SIGNALING] queued offline OnlineChatEnvelope from=${fromOnlineId} to=${cleanTarget} kind=${kind}`
    );
  } catch (err) {
    console.error(
      `[SIGNALING] failed to queue offline OnlineChatEnvelope from=${fromOnlineId} to=${cleanTarget}:`,
      err
    );
  }
}

async function flushPendingEnvelopesForSocket(ws, normKey, cleanKey) {
  if (!mongoConnected || !pendingEnvelopesCol) return;
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  try {
    const pendingDocs = await pendingEnvelopesCol
      .find({ toOnlineId: normKey })
      .sort({ createdAt: 1 })
      .toArray();
    if (!pendingDocs.length) return;

    const deliveredIds = [];
    for (const doc of pendingDocs) {
      if (ws.readyState !== WebSocket.OPEN) break;
      if (doc && doc.payload && sendJsonSafe(ws, doc.payload)) {
        deliveredIds.push(doc._id);
      }
    }
    if (deliveredIds.length > 0) {
      await pendingEnvelopesCol.deleteMany({ _id: { $in: deliveredIds } });
      console.log(
        `[SIGNALING] flushed ${deliveredIds.length} queued OnlineChatEnvelope(s) to=${cleanKey}`
      );
    }
  } catch (err) {
    console.error(
      `[SIGNALING] failed to flush queued OnlineChatEnvelopes to=${cleanKey}:`,
      err
    );
  }
}

const server = http.createServer(app);
const wss = new WebSocketServer({ server });

wss.on("connection", (ws) => {
  ws.isAlive = true;
  ws.onlineKey = null;
  ws.normalizedKey = null;

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (rawData) => {
    let msg;
    try {
      const text =
        typeof rawData === "string" ? rawData : rawData.toString("utf8");
      msg = JSON.parse(text);
    } catch {
      sendJsonSafe(ws, {
        type: "ERROR",
        code: "INVALID_JSON",
        message: "Malformed JSON frame",
      });
      return;
    }

    if (!msg || typeof msg !== "object") return;
    const msgType = typeof msg.type === "string" ? msg.type.trim().toUpperCase() : "";

    // 1. Application-level PING -> PONG
    if (msgType === "PING") {
      sendJsonSafe(ws, { type: "PONG", ts: Date.now() });
      return;
    }

    // 2. REGISTER
    if (msgType === "REGISTER") {
      const rawKey =
        msg.onlineKey ??
        msg.online_key ??
        msg.userId ??
        msg.from ??
        msg.key ??
        "";
      const cleanKey = typeof rawKey === "string" ? rawKey.trim() : "";
      const normKey = normalizeWsKey(cleanKey);

      if (!normKey) {
        sendJsonSafe(ws, {
          type: "REGISTER_RESULT",
          ok: false,
          reason: "INVALID_KEY",
          message: "Missing or invalid online key",
        });
        return;
      }

      // If this socket previously registered another key, remove the old mapping
      if (ws.normalizedKey && ws.normalizedKey !== normKey) {
        if (clientsByKey.get(ws.normalizedKey) === ws) {
          clientsByKey.delete(ws.normalizedKey);
        }
      }

      // Close previous active session for the same key with code 4000
      const previousWs = clientsByKey.get(normKey);
      if (previousWs && previousWs !== ws) {
        try {
          previousWs.close(4000, "Session replaced by newer connection");
        } catch {
          // ignore close errors on stale socket
        }
      }

      ws.onlineKey = cleanKey;
      ws.normalizedKey = normKey;
      clientsByKey.set(normKey, ws);

      sendJsonSafe(ws, {
        type: "REGISTER_RESULT",
        ok: true,
        online_key: cleanKey,
        onlineKey: cleanKey,
      });
      void flushPendingEnvelopesForSocket(ws, normKey, cleanKey);
      return;
    }

    // 3. Relay all other signaling frames to target peer
    const rawTarget =
      msg.to ??
      msg.targetOnlineKey ??
      msg.target_online_key ??
      msg.targetKey ??
      "";
    const cleanTarget = typeof rawTarget === "string" ? rawTarget.trim() : "";
    const normTarget = normalizeWsKey(cleanTarget);

    if (!normTarget) {
      sendJsonSafe(ws, {
        type: "ERROR",
        code: "MISSING_TARGET",
        message: "Missing target peer key",
      });
      return;
    }

    const fromKey =
      typeof msg.from === "string" && msg.from.trim()
        ? msg.from.trim()
        : ws.onlineKey || "";
    const forwarded = {
      ...msg,
      from: fromKey,
    };

    const targetWs = clientsByKey.get(normTarget);
    if (!targetWs || targetWs.readyState !== WebSocket.OPEN) {
      const chatInfo = extractOnlineChatEnvelopeInfo(msg);
      if (chatInfo.isChatEnvelope) {
        if (chatInfo.kind === "PEER_PRESENCE") {
          // Presence heartbeats are ephemeral: drop silently without emitting call SIGNAL_FAILED
          return;
        }
        void queueOfflineOnlineChatEnvelope({
          toOnlineId: normTarget,
          cleanTarget,
          fromOnlineId: fromKey || ws.normalizedKey || "<unknown>",
          payload: forwarded,
          kind: chatInfo.kind || "CHAT_ENVELOPE",
        });
        return;
      }

      sendJsonSafe(ws, {
        type: "SIGNAL_FAILED",
        to: cleanTarget,
        signalType: msg.type || "",
        reason: "PEER_OFFLINE",
      });
      return;
    }

    sendJsonSafe(targetWs, forwarded);
  });

  const cleanup = () => {
    if (ws.normalizedKey && clientsByKey.get(ws.normalizedKey) === ws) {
      clientsByKey.delete(ws.normalizedKey);
    }
  };

  ws.on("close", cleanup);
  ws.on("error", cleanup);
});

// 25-second WebSocket ping/pong heartbeat
const heartbeatTimer = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    try {
      ws.ping();
    } catch {
      ws.terminate();
    }
  }
}, WS_HEARTBEAT_INTERVAL_MS);

wss.on("close", () => {
  clearInterval(heartbeatTimer);
});

// ---------------------------------------------------------------------------
// Startup & Graceful Shutdown
// ---------------------------------------------------------------------------
async function ensureMediaDirs() {
  const dirs = [
    path.resolve(MEDIA_ROOT, "avatars"),
    path.resolve(MEDIA_ROOT, "relay"),
  ];
  for (const dir of dirs) {
    try {
      await fsp.mkdir(dir, { recursive: true });
    } catch (err) {
      console.warn(`[media] Failed to create directory ${dir}:`, err.message);
    }
  }
}

async function start() {
  await ensureMediaDirs();
  await connectMongo();
  server.listen(PORT, HOST, () => {
    console.log(
      `[layover-signaling] Listening on http://${HOST}:${PORT} (mediaRoot=${MEDIA_ROOT})`
    );
  });
}

async function shutdown(signal) {
  console.log(`[layover-signaling] Received ${signal}, shutting down...`);
  clearInterval(heartbeatTimer);
  wss.close();
  server.close(async () => {
    if (mongoClient) {
      try {
        await mongoClient.close();
      } catch {
        // ignore
      }
    }
    process.exit(0);
  });
}

process.on("SIGINT", () => shutdown("SIGINT"));
process.on("SIGTERM", () => shutdown("SIGTERM"));

start();
