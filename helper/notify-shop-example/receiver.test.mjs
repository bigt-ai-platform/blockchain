import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { createServer } from 'node:http';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

import { createReceiver, rawValueOf, toRawAmount, verifySignature } from './receiver.mjs';

const SHOP = '1ShopAddress000000000000000000000000';
const SECRET = 'whsec_test_secret';

function startStubNode() {
  const state = { outputs: [], calls: 0 };
  const server = createServer((req, res) => {
    state.calls += 1;
    const payload = JSON.stringify({ outputs: state.outputs });
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(payload);
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ state, server, url: `http://127.0.0.1:${server.address().port}` });
    });
  });
}

function startReceiver(nodeUrl) {
  const dir = mkdtempSync(join(tmpdir(), 'shop-'));
  const { server, store } = createReceiver({
    shopAddress: SHOP,
    nodeUrl,
    secret: SECRET,
    skewSeconds: 300,
    orderFile: join(dir, 'orders.json'),
    baseDecimals: 6,
    walletWebBase: 'https://wallet.bigt.ai',
    walletScheme: 'bigtai://',
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      resolve({ store, base: `http://127.0.0.1:${server.address().port}`, server });
    });
  });
}

function sign(secret, raw, t = Math.floor(Date.now() / 1000)) {
  const v1 = createHmac('sha256', secret).update(`${t}.`).update(raw).digest('hex');
  return { header: `t=${t},v1=${v1}`, t };
}

async function createOrder(base, body = { amount: '1.5', tokenId: 'bc' }) {
  const res = await fetch(`${base}/orders`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body),
  });
  assert.equal(res.status, 201);
  return res.json();
}

async function webhook(base, event, { secret = SECRET, t, eventId } = {}) {
  const raw = Buffer.from(JSON.stringify(event));
  const signed = sign(secret, raw, t);
  const res = await fetch(`${base}/webhooks/bigtai`, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      'x-bigt-ai-signature': signed.header,
      'x-bigt-ai-event-id': eventId ?? event.eventId,
    },
    body: raw,
  });
  return { status: res.status, body: await res.json() };
}

function paymentEvent(order, txHash, overrides = {}) {
  return {
    eventId: `evt_${txHash}`,
    event: 'payment.finalized',
    createdAt: Math.floor(Date.now() / 1000),
    subscriptionId: 'sub_test',
    chain: 'L0',
    txHash,
    blockHash: 'bb11',
    chainLength: 100,
    finality: 'FINALIZED',
    checkpointEpoch: 9,
    checkpointHash: 'cc22',
    checkpointChainLength: 112,
    finalityDepth: 12,
    payments: [
      {
        address: SHOP,
        tokenId: order.tokenId,
        amount: order.amountRaw,
        outputIndex: 0,
        memo: order.memo,
      },
    ],
    ...overrides,
  };
}

function chainOutput(order, txHash, amountRaw = order.amountRaw, overrides = {}) {
  return {
    hashHex: txHash,
    tokenId: order.tokenId,
    memo: order.memo,
    confirmed: true,
    coinbase: false,
    value: { value: amountRaw },
    ...overrides,
  };
}

test('amount conversion is exact and rejects malformed input', () => {
  assert.equal(toRawAmount('1.5', 6), '1500000');
  assert.equal(toRawAmount('0.000001', 6), '1');
  assert.equal(toRawAmount('2', 0), '2');
  assert.throws(() => toRawAmount('1.2345678', 6));
  assert.throws(() => toRawAmount('0', 6));
  assert.throws(() => toRawAmount('abc', 6));
});

test('rawValueOf handles Coin objects, scalars and junk', () => {
  assert.equal(rawValueOf({ value: { value: '1000' } }), 1000n);
  assert.equal(rawValueOf({ value: '1000' }), 1000n);
  assert.equal(rawValueOf({ value: 'nope' }), 0n);
});

test('signature verification rejects tampering and stale timestamps', () => {
  const raw = Buffer.from('{"a":1}');
  const now = 1_700_000_000;
  const { header } = sign(SECRET, raw, now);
  assert.equal(verifySignature(SECRET, header, raw, now, 300).ok, true);
  assert.equal(verifySignature(SECRET, header, Buffer.from('{"a":2}'), now, 300).ok, false);
  assert.equal(verifySignature(SECRET, header, raw, now + 301, 300).ok, false);
  assert.equal(verifySignature(SECRET, undefined, raw, now, 300).ok, false);
});

test('order creation exposes a wallet-scannable request', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base, { amount: '2.25', tokenId: 'bc', memo: 'cart-77' });
  assert.equal(order.amountRaw, '2250000');
  assert.equal(order.status, 'pending');
  assert.equal(order.memo, 'cart-77');

  const json = JSON.parse(order.request.json);
  assert.deepEqual(json, { address: SHOP, quantity: '2.25', tokenid: 'bc', memo: 'cart-77' });
  assert.match(order.request.webLink, /^https:\/\/wallet\.bigt\.ai\/home\/payment\?/);
  assert.match(order.request.deepLink, /^bigtai:\/\/\/home\/payment\?/);
});

test('a confirmed on-chain payment marks the order paid', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base);
  node.state.outputs = [chainOutput(order, 'tx1')];

  const result = await webhook(app.base, paymentEvent(order, 'tx1'));
  assert.equal(result.status, 200);
  assert.equal(result.body.results[0].action, 'paid');

  const stored = await (await fetch(`${app.base}/orders/${order.id}`)).json();
  assert.equal(stored.status, 'paid');
  assert.equal(stored.paidRaw, order.amountRaw);
  assert.equal(stored.payments.length, 1);
});

test('replaying the same event does not credit twice', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base, { amount: '1', tokenId: 'bc' });
  node.state.outputs = [chainOutput(order, 'tx2')];
  const event = paymentEvent(order, 'tx2');

  assert.equal((await webhook(app.base, event)).status, 200);
  const replay = await webhook(app.base, event);
  assert.equal(replay.status, 200);
  assert.equal(replay.body.duplicate, true);

  const stored = await (await fetch(`${app.base}/orders/${order.id}`)).json();
  assert.equal(stored.payments.length, 1);
});

test('a forged or stale callback is rejected', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base);
  node.state.outputs = [chainOutput(order, 'tx3')];
  const event = paymentEvent(order, 'tx3');

  assert.equal((await webhook(app.base, event, { secret: 'whsec_wrong' })).status, 401);
  assert.equal(
    (await webhook(app.base, event, { t: Math.floor(Date.now() / 1000) - 3600 })).status,
    401,
  );

  const stored = await (await fetch(`${app.base}/orders/${order.id}`)).json();
  assert.equal(stored.status, 'pending');
});

test('a callback the chain has not confirmed yet is retried, not credited', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base);
  const event = paymentEvent(order, 'tx4');

  assert.equal((await webhook(app.base, event)).status, 503);

  // Node catches up: the notifier retries the same event.
  node.state.outputs = [chainOutput(order, 'tx4')];
  const retry = await webhook(app.base, event);
  assert.equal(retry.status, 200);
  assert.equal(retry.body.results[0].action, 'paid');
});

test('the chain check wins over the callback: a wrong memo credits nothing', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base);
  // The node only holds a payment with a different memo: the callback's claim
  // does not match any output, so nothing is credited and the notifier retries.
  node.state.outputs = [chainOutput(order, 'tx5', order.amountRaw, { memo: 'other-memo' })];

  assert.equal((await webhook(app.base, paymentEvent(order, 'tx5'))).status, 503);
  const stored = await (await fetch(`${app.base}/orders/${order.id}`)).json();
  assert.equal(stored.status, 'pending');
});

test('an unknown memo is accepted and ignored (no endless retries)', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base);
  const event = paymentEvent(order, 'tx6');
  event.payments[0].memo = 'not-our-order';

  const result = await webhook(app.base, event);
  assert.equal(result.status, 200);
  assert.equal(result.body.results[0].action, 'unknown-order');
});

test('partial payments accumulate and only complete when the total arrives', async (t) => {
  const node = await startStubNode();
  const app = await startReceiver(node.url);
  t.after(() => { app.server.close(); node.server.close(); });

  const order = await createOrder(app.base, { amount: '2', tokenId: 'bc' });

  node.state.outputs = [chainOutput(order, 'tx7', '500000')];
  const first = await webhook(app.base, paymentEvent(order, 'tx7'));
  assert.equal(first.status, 200);
  assert.equal(first.body.results[0].action, 'underpaid');

  node.state.outputs = [
    chainOutput(order, 'tx7', '500000'),
    chainOutput(order, 'tx8', '1500000'),
  ];
  const second = await webhook(app.base, paymentEvent(order, 'tx8'));
  assert.equal(second.status, 200);
  assert.equal(second.body.results[0].action, 'paid');

  const stored = await (await fetch(`${app.base}/orders/${order.id}`)).json();
  assert.equal(stored.paidRaw, '2000000');
});
