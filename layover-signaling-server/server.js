"use strict";

const http = require("http");
const fs = require("fs");
const fsp = fs.promises;
const path = require("path");
const crypto = require("crypto");
const express = require("express");
const { WebSocketServer, WebSocket } = require("ws");
const { MongoClient } = require("mongodb");
const bcrypt = require("bcryptjs");
const jwt = require("jsonwebtoken");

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
const BCRYPT_ROUNDS = 10;

// ---------------------------------------------------------------------------
// MongoDB State
// ---------------------------------------------------------------------------
let mongoClient = null;
let db = null;
let usersCol = null;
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
    chatBackupsCol = db.collection("chat_backups");
    mediaMetaCol = db.collection("media_meta");

    await Promise.all([
      usersCol.createIndex({ onlineId: 1 }, { unique: true }),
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

function serializeUser(doc) {
  return {
    onlineId: doc.onlineId,
    username: doc.username,
    age: doc.age ?? null,
    gender: doc.gender ?? null,
    onlinePublicKey: doc.onlinePublicKey ?? null,
    avatarUpdatedAt: doc.avatarUpdatedAt ?? null,
    createdAt: doc.createdAt ?? null,
    updatedAt: doc.updatedAt ?? null,
  };
}

function signAuthToken(userDoc) {
  return jwt.sign(
    {
      sub: userDoc.onlineId,
      onlineId: userDoc.onlineId,
      username: userDoc.username,
    },
    JWT_SECRET,
    { expiresIn: JWT_EXPIRES_IN }
  );
}

function requireMongo(req, res, next) {
  if (!mongoConnected || !usersCol || !chatBackupsCol || !mediaMetaCol) {
    if (req.path && req.path.startsWith("/api/auth")) {
      console.warn(`[AUTH] ${req.method} ${req.path} status=503 reason=DATABASE_UNAVAILABLE`);
    }
    return res.status(503).json({ error: "DATABASE_UNAVAILABLE" });
  }
  return next();
}

function requireAuth(req, res, next) {
  const authHeader = req.headers.authorization || "";
  const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
  if (!match) {
    return res.status(401).json({ error: "UNAUTHORIZED" });
  }
  try {
    const decoded = jwt.verify(match[1], JWT_SECRET);
    const onlineId =
      typeof decoded.onlineId === "string" && decoded.onlineId.trim()
        ? decoded.onlineId.trim()
        : typeof decoded.sub === "string" && decoded.sub.trim()
          ? decoded.sub.trim()
          : "";
    if (!onlineId) {
      return res.status(401).json({ error: "UNAUTHORIZED" });
    }
    req.onlineId = onlineId;
    req.authPayload = decoded;
    return next();
  } catch {
    return res.status(401).json({ error: "UNAUTHORIZED" });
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

// POST /api/auth/signup
app.post("/api/auth/signup", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const onlineId =
    typeof body.onlineId === "string" ? body.onlineId.trim() : "";
  const username =
    typeof body.username === "string" ? body.username.trim() : "";
  try {
    const password = typeof body.password === "string" ? body.password : "";
    const age =
      body.age !== undefined && body.age !== null && body.age !== ""
        ? Number(body.age)
        : null;
    const gender =
      typeof body.gender === "string" && body.gender.trim()
        ? body.gender.trim()
        : null;
    const onlinePublicKey =
      typeof body.onlinePublicKey === "string" && body.onlinePublicKey.trim()
        ? body.onlinePublicKey.trim()
        : null;

    if (!onlineId || !/^[A-Za-z0-9_-]{4,32}$/.test(onlineId)) {
      console.warn(
        `[AUTH signup] onlineId=${onlineId || "<empty>"} username=${username || "<empty>"} status=400 reason=INVALID_ONLINE_ID`
      );
      return res.status(400).json({ error: "INVALID_ONLINE_ID" });
    }
    if (!username) {
      console.warn(
        `[AUTH signup] onlineId=${onlineId} username=<empty> status=400 reason=INVALID_USERNAME`
      );
      return res.status(400).json({ error: "INVALID_USERNAME" });
    }
    if (!password || password.length < 4) {
      console.warn(
        `[AUTH signup] onlineId=${onlineId} username=${username} status=400 reason=INVALID_PASSWORD`
      );
      return res.status(400).json({ error: "INVALID_PASSWORD" });
    }
    if (age !== null && (!Number.isFinite(age) || age < 13 || age > 120)) {
      console.warn(
        `[AUTH signup] onlineId=${onlineId} username=${username} status=400 reason=INVALID_AGE`
      );
      return res.status(400).json({ error: "INVALID_AGE" });
    }

    const existingUser = await usersCol.findOne(
      {
        $or: [
          { onlineId },
          { onlineId: onlineId.toUpperCase() },
          { onlineIdLower: onlineId.toLowerCase() },
        ],
      },
      { projection: { _id: 1 } }
    );
    if (existingUser) {
      console.warn(
        `[AUTH signup] onlineId=${onlineId} username=${username} status=409 reason=ONLINE_ID_TAKEN`
      );
      return res.status(409).json({ error: "ONLINE_ID_TAKEN" });
    }

    const passwordHash = await bcrypt.hash(password, BCRYPT_ROUNDS);
    const now = new Date();
    const userDoc = {
      onlineId,
      onlineIdLower: onlineId.toLowerCase(),
      username,
      usernameLower: username.toLowerCase(),
      passwordHash,
      age: age !== null ? Math.trunc(age) : null,
      gender,
      onlinePublicKey,
      createdAt: now,
      updatedAt: now,
    };

    try {
      await usersCol.insertOne(userDoc);
    } catch (insertErr) {
      if (insertErr && insertErr.code === 11000) {
        console.warn(
          `[AUTH signup] onlineId=${onlineId} username=${username} status=409 reason=ONLINE_ID_TAKEN`
        );
        return res.status(409).json({ error: "ONLINE_ID_TAKEN" });
      }
      throw insertErr;
    }

    const token = signAuthToken(userDoc);
    console.log(
      `[AUTH signup] onlineId=${onlineId} username=${username} status=201 reason=OK`
    );
    return res.status(201).json({
      token,
      user: serializeUser(userDoc),
    });
  } catch (err) {
    console.error(
      `[AUTH signup] onlineId=${onlineId || "<empty>"} username=${username || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
      err
    );
    return res.status(500).json({ error: "INTERNAL_SERVER_ERROR" });
  }
});

// POST /api/auth/login
app.post("/api/auth/login", jsonParser, requireMongo, async (req, res) => {
  const body = req.body || {};
  const rawIdentifier =
    typeof body.onlineId === "string" && body.onlineId.trim()
      ? body.onlineId.trim()
      : typeof body.username === "string" && body.username.trim()
        ? body.username.trim()
        : "";
  try {
    const password = typeof body.password === "string" ? body.password : "";
    const onlinePublicKey =
      typeof body.onlinePublicKey === "string" && body.onlinePublicKey.trim()
        ? body.onlinePublicKey.trim()
        : null;

    if (!rawIdentifier || !password) {
      console.warn(
        `[AUTH login] onlineId=${rawIdentifier || "<empty>"} status=401 reason=MISSING_CREDENTIALS`
      );
      return res.status(401).json({ error: "INVALID_CREDENTIALS" });
    }

    let userDoc = await usersCol.findOne({ onlineId: rawIdentifier });
    if (!userDoc) {
      userDoc = await usersCol.findOne({ onlineIdLower: rawIdentifier.toLowerCase() });
    }
    if (!userDoc) {
      userDoc = await usersCol.findOne({ onlineId: rawIdentifier.toUpperCase() });
    }
    if (!userDoc) {
      userDoc = await usersCol.findOne({
        usernameLower: rawIdentifier.toLowerCase(),
      });
    }
    if (!userDoc || typeof userDoc.passwordHash !== "string") {
      console.warn(
        `[AUTH login] onlineId=${rawIdentifier} status=401 reason=USER_NOT_FOUND`
      );
      return res.status(401).json({ error: "INVALID_CREDENTIALS" });
    }

    const validPassword = await bcrypt.compare(password, userDoc.passwordHash);
    if (!validPassword) {
      console.warn(
        `[AUTH login] onlineId=${userDoc.onlineId} status=401 reason=PASSWORD_MISMATCH`
      );
      return res.status(401).json({ error: "INVALID_CREDENTIALS" });
    }

    if (onlinePublicKey && onlinePublicKey !== userDoc.onlinePublicKey) {
      const updatedAt = new Date();
      await usersCol.updateOne(
        { _id: userDoc._id },
        { $set: { onlinePublicKey, updatedAt } }
      );
      userDoc = { ...userDoc, onlinePublicKey, updatedAt };
    }

    const token = signAuthToken(userDoc);
    console.log(
      `[AUTH login] onlineId=${userDoc.onlineId} status=200 reason=OK`
    );
    return res.json({
      token,
      user: serializeUser(userDoc),
    });
  } catch (err) {
    console.error(
      `[AUTH login] onlineId=${rawIdentifier || "<empty>"} status=500 reason=INTERNAL_SERVER_ERROR`,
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

    const targetWs = clientsByKey.get(normTarget);
    if (!targetWs || targetWs.readyState !== WebSocket.OPEN) {
      sendJsonSafe(ws, {
        type: "SIGNAL_FAILED",
        to: cleanTarget,
        signalType: msg.type || "",
        reason: "PEER_OFFLINE",
      });
      return;
    }

    const forwarded = {
      ...msg,
      from:
        typeof msg.from === "string" && msg.from.trim()
          ? msg.from.trim()
          : ws.onlineKey || "",
    };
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
