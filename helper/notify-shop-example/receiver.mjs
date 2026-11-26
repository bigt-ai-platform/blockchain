#!/usr/bin/env node
/**
 * Reference shop-side receiver for bigt-ai `payment.finalized` callbacks.
 *
 * The callback is a *hint*, never proof: this service re-reads the chain before
 * it marks an order paid, so a forged, replayed or optimistic callback cannot
 * release goods. Nothing here trusts the payload's amount, address or memo —
 * they are only used to look up what to verify.
 *
 * Zero dependencies (node:crypto / node:http / node:fs) so it is easy to port
 * to another stack. See README.md for the registration step and the status-code
 * contract that makes the notifier retry correctly.
 */
import { createServer } from 'node:http';
import { createHmac, randomUUID, timingSafeEqual } from 'node:crypto';
import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const MAX_BODY_BYTES = 256 * 1024;
const MAX_REMEMBERED_EVENTS = 2000;

function env(name, fallback) {
  const v = process.env[name];
  return v === undefined || v === '' ? fallback : v;
}

/** Convert a display amount ("1.5") to raw base units ("1500000"). */
export function toRawAmount(display, decimals) {
  const s = String(display).trim();
  if (!/^\d+(\.\d+)?$/.test(s)) throw new Error('amount must be a positive decimal string');
  const [whole, frac = ''] = s.split('.');
  if (frac.length > decimals) throw new Error(`amount has more than ${decimals} decimal places`);
  const raw = BigInt(whole + frac.padEnd(decimals, '0'));
  if (raw <= 0n) throw new Error('amount must be greater than zero');
  return raw.toString();
}

/** Raw value of a serialized UTXO's Coin (object or scalar). */
export function rawValueOf(output) {
  const v = output && typeof output === 'object' && output.value && typeof output.value === 'object'
    ? output.value.value
    : output?.value;
  try {
    return BigInt(String(v ?? 0));
  } catch {
    return 0n;
  }
}

class Store {
  constructor(file) {
    this.file = file;
    this.data = this.load();
  }

  load() {
    try {
      const parsed = JSON.parse(readFileSync(this.file, 'utf8'));
      return {
        orders: parsed.orders && typeof parsed.orders === 'object' ? parsed.orders : {},
        events: Array.isArray(parsed.events) ? parsed.events.filter((e) => typeof e === 'string') : [],
      };
    } catch (e) {
      if (e.code === 'ENOENT') return { orders: {}, events: [] };
      throw e;
    }
  }

  /** Durable before the caller answers 2xx (temp file + rename). */
  save() {
    mkdirSync(dirname(this.file), { recursive: true });
    const tmp = `${this.file}.tmp`;
    writeFileSync(tmp, JSON.stringify(this.data, null, 2));
    renameSync(tmp, this.file);
  }

  seen(eventId) {
    return this.data.events.includes(eventId);
  }

  remember(eventId) {
    if (this.data.events.includes(eventId)) return;
    this.data.events.push(eventId);
    if (this.data.events.length > MAX_REMEMBERED_EVENTS) {
      this.data.events.splice(0, this.data.events.length - MAX_REMEMBERED_EVENTS);
    }
  }
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        reject(Object.assign(new Error('body too large'), { statusCode: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

function sendJson(res, status, body) {
  const payload = JSON.stringify(body);
  res.writeHead(status, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(payload) });
  res.end(payload);
}

/**
 * Verify `X-Bigt-ai-Signature: t=<unix>,v1=<hex>` over `t + "." + rawBody`.
 * The raw bytes are used on purpose: re-serializing parsed JSON breaks the HMAC.
 */
export function verifySignature(secret, header, rawBody, nowSeconds, skewSeconds) {
  if (!header) return { ok: false, reason: 'missing signature header' };
  const parts = {};
  for (const piece of String(header).split(',')) {
    const idx = piece.indexOf('=');
    if (idx > 0) parts[piece.slice(0, idx).trim()] = piece.slice(idx + 1).trim();
  }
  const t = Number(parts.t);
  if (!Number.isFinite(t) || !parts.v1) return { ok: false, reason: 'malformed signature header' };
  if (Math.abs(nowSeconds - t) > skewSeconds) return { ok: false, reason: 'timestamp outside allowed skew' };
  const expected = createHmac('sha256', secret).update(`${t}.`).update(rawBody).digest();
  const given = Buffer.from(parts.v1, 'hex');
  if (given.length !== expected.length || !timingSafeEqual(given, expected)) {
    return { ok: false, reason: 'signature mismatch' };
  }
  return { ok: true };
}

export function createReceiver(config, options = {}) {
  const { shopAddress, nodeUrl, secret } = config;
  if (!shopAddress) throw new Error('SHOP_ADDRESS is required');
  if (!secret) throw new Error('NOTIFY_SECRET is required');
  if (!nodeUrl) throw new Error('NODE_URL is required');

  const fetchImpl = options.fetch ?? fetch;
  const now = options.now ?? (() => Date.now());
  const store = new Store(config.orderFile);

  const byMemo = () => {
    const map = new Map();
    for (const order of Object.values(store.data.orders)) {
      if (!map.has(order.memo)) map.set(order.memo, order);
    }
    return map;
  };

  function paymentRequest(order) {
    const fields = {
      address: shopAddress,
      amount: order.amountDisplay,
      tokenid: order.tokenId,
      memo: order.memo,
    };
    const query = new URLSearchParams(fields).toString();
    return {
      // Exactly what the wallet's scanner understands (Java-wallet compatible).
      json: JSON.stringify({
        address: fields.address,
        quantity: fields.amount,
        tokenid: fields.tokenid,
        memo: fields.memo,
      }),
      webLink: `${config.walletWebBase.replace(/\/+$/, '')}/home/payment?${query}`,
      // The wallet appends the path to its scheme base as `bigtai://` + `/home/payment`.
      deepLink: `${config.walletScheme.replace(/\/+$/, '')}///home/payment?${query}`,
    };
  }

  function publicOrder(order) {
    return { ...order, request: paymentRequest(order) };
  }

  function createOrder(input) {
    const tokenId = String(input.tokenId ?? 'bc');
    const decimals = tokenId === 'bc' ? config.baseDecimals : Number(input.decimals ?? 0);
    const amountRaw = toRawAmount(input.amount, decimals);
    const id = `ord_${randomUUID().replace(/-/g, '').slice(0, 16)}`;
    const order = {
      id,
      // Put the order id on-chain as the payment memo, so a single receiving
      // address can serve every order.
      memo: String(input.memo ?? id),
      tokenId,
      decimals,
      amountDisplay: String(input.amount),
      amountRaw,
      status: 'pending',
      createdAt: now(),
      updatedAt: now(),
      payments: [],
      paidRaw: '0',
      overpaid: false,
    };
    if (byMemo().has(order.memo)) throw Object.assign(new Error('memo already in use'), { statusCode: 409 });
    store.data.orders[id] = order;
    store.save();
    return publicOrder(order);
  }

  /** Confirmed outputs paying the shop, as the node sees them right now. */
  async function outputsToShop() {
    const url = `${nodeUrl.replace(/\/+$/, '')}/getOutputsHistory`;
    const res = await fetchImpl(url, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ fromaddress: '', toaddress: shopAddress, starttime: null, endtime: null }),
    });
    if (!res.ok) throw Object.assign(new Error(`node HTTP ${res.status}`), { statusCode: 503 });
    const body = await res.json();
    if (!body || !Array.isArray(body.outputs)) throw new Error('node returned no outputs list');
    return body.outputs;
  }

  function credit(order, txHash, raw) {
    if (raw <= 0n) return false;
    if (order.payments.some((p) => p.txHash === txHash)) return false; // idempotent per tx
    order.payments.push({ txHash, amountRaw: raw.toString(), at: now() });
    const total = order.payments.reduce((acc, p) => acc + BigInt(p.amountRaw), 0n);
    order.paidRaw = total.toString();
    order.overpaid = total > BigInt(order.amountRaw);
    order.status = total >= BigInt(order.amountRaw) ? 'paid' : 'underpaid';
    order.updatedAt = now();
    return true;
  }

  async function handleWebhook(req, res) {
    const raw = await readBody(req);
    const checked = verifySignature(
      secret,
      req.headers['x-bigt-ai-signature'],
      raw,
      Math.floor(now() / 1000),
      config.skewSeconds,
    );
    if (!checked.ok) return sendJson(res, 401, { error: checked.reason });

    let event;
    try {
      event = JSON.parse(raw.toString('utf8'));
    } catch {
      return sendJson(res, 400, { error: 'body is not JSON' });
    }

    const eventId = req.headers['x-bigt-ai-event-id'] || event.eventId;
    if (!eventId) return sendJson(res, 400, { error: 'missing eventId' });
    if (store.seen(eventId)) return sendJson(res, 200, { duplicate: true });

    if (event.event !== 'payment.finalized') {
      store.remember(eventId);
      store.save();
      return sendJson(res, 200, { ignored: event.event ?? 'unknown event' });
    }

    const payments = Array.isArray(event.payments) ? event.payments : [];
    if (payments.length === 0 || typeof event.txHash !== 'string') {
      store.remember(eventId);
      store.save();
      return sendJson(res, 200, { ignored: 'event carries no verifiable payment' });
    }

    let outputs;
    try {
      outputs = await outputsToShop();
    } catch (e) {
      // Cannot verify right now: let the notifier retry from its backoff.
      return sendJson(res, 503, { error: `chain check failed: ${e.message}` });
    }

    const orders = byMemo();
    const results = [];
    const pending = []; // verified on-chain, but nothing credit-worthy yet

    for (const payment of payments) {
      const order = orders.get(String(payment?.memo ?? ''));
      if (!order) {
        results.push({ memo: payment?.memo, action: 'unknown-order' });
        continue;
      }
      if (String(payment.address) !== shopAddress || String(payment.tokenId) !== order.tokenId) {
        results.push({ orderId: order.id, action: 'not-our-payment' });
        continue;
      }
      const rows = outputs.filter(
        (o) =>
          (o.hashHex ?? o.txhash) === event.txHash &&
          String(o.tokenId) === order.tokenId &&
          String(o.memo ?? '') === order.memo &&
          o.confirmed === true &&
          o.coinbase !== true,
      );
      if (rows.length === 0) {
        // The node has not indexed/confirmed that output yet.
        pending.push(order.id);
        continue;
      }
      const raw = rows.reduce((acc, o) => acc + rawValueOf(o), 0n);
      credit(order, event.txHash, raw);
      results.push({ orderId: order.id, action: order.status, paidRaw: order.paidRaw });
    }

    store.save();
    if (pending.length > 0) {
      // Not remembered: the retry must be allowed to verify this event again.
      // Re-crediting is prevented per txHash, so retries are safe.
      return sendJson(res, 503, { error: 'payment not confirmed by the node yet', pending });
    }
    store.remember(eventId);
    store.save();
    return sendJson(res, 200, { results });
  }

  const server = createServer((req, res) => {
    const url = new URL(req.url ?? '/', 'http://localhost');
    const route = `${req.method} ${url.pathname}`;

    const fail = (e) => sendJson(res, e.statusCode ?? 500, { error: e.message ?? 'internal error' });

    if (route === 'GET /healthz') return sendJson(res, 200, { ok: true, orders: Object.keys(store.data.orders).length });

    if (route === 'POST /orders') {
      return readBody(req)
        .then((raw) => {
          let input;
          try {
            input = JSON.parse(raw.toString('utf8'));
          } catch {
            return sendJson(res, 400, { error: 'body is not JSON' });
          }
          try {
            return sendJson(res, 201, createOrder(input));
          } catch (e) {
            return sendJson(res, e.statusCode ?? 400, { error: e.message });
          }
        })
        .catch(fail);
    }

    const match = url.pathname.match(/^\/orders\/([A-Za-z0-9_-]+)$/);
    if (req.method === 'GET' && match) {
      const order = store.data.orders[match[1]];
      return order ? sendJson(res, 200, publicOrder(order)) : sendJson(res, 404, { error: 'unknown order' });
    }

    if (route === 'POST /webhooks/bigtai') return handleWebhook(req, res).catch(fail);

    return sendJson(res, 404, { error: 'not found' });
  });

  return { server, store, createOrder };
}

export function configFromEnv() {
  return {
    port: Number(env('PORT', '8080')),
    shopAddress: env('SHOP_ADDRESS'),
    nodeUrl: env('NODE_URL', 'https://eu1.bigtangle.org:8082'),
    secret: env('NOTIFY_SECRET'),
    skewSeconds: Number(env('HMAC_SKEW_SECONDS', '300')),
    orderFile: env('ORDER_FILE', 'orders.json'),
    baseDecimals: Number(env('BASE_DECIMALS', '6')),
    walletWebBase: env('WALLET_WEB_BASE', 'https://wallet.bigt.ai'),
    walletScheme: env('WALLET_SCHEME', 'bigtai://'),
  };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const config = configFromEnv();
  const { server } = createReceiver(config);
  server.listen(config.port, () => {
    console.log(`[shop] listening on :${config.port}, verifying via ${config.nodeUrl}`);
  });
}
