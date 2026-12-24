import sqlite3InitModule from "./sqlite/sqlite3.mjs";

const name = new URL(self.location.href).searchParams.get("name");
const lockName = `reaktor-sqlite-${name}`;
const IdleRelease = 250;
const Headroom = 4;
const OpenAttempts = 3;
let sqlite;
let pool;
let database;
let ephemeralMemory = false;
let session;
let idleTimer;
let transaction = false;
let queued = 0;
let pending = Promise.resolve();
const IdempotentSchema = /^\s*CREATE\s+(?:UNIQUE\s+)?(?:TABLE|INDEX|TRIGGER|VIEW)\s+IF\s+NOT\s+EXISTS\b/i;
const schema = new Set();
const handoff = typeof BroadcastChannel === "function" ? new BroadcastChannel(lockName) : undefined;
if (handoff) handoff.onmessage = () => { if (!transaction && queued === 0) release(); };

function openInMemory(reason) {
    if (database && ephemeralMemory) return;
    ephemeralMemory = true;
    database = new sqlite.oo1.DB(":memory:", "ct");
    for (const statement of schema) database.exec(statement);
    console.warn(`[reaktor-sqlite] OPFS unavailable (${reason}); running in-memory SQLite for ${name}`);
}

async function open() {
    if (!/^[A-Za-z0-9_-]+$/.test(name || "")) throw new Error("Invalid database name");
    sqlite ||= await sqlite3InitModule();
    if (ephemeralMemory) {
        if (!database) openInMemory("ephemeral-session");
        return;
    }
    if (!navigator.storage?.getDirectory || !navigator.locks) {
        openInMemory("missing OPFS or Web Locks");
        return;
    }
    for (let attempt = 1; ; attempt++) {
        try {
            if (pool) await pool.unpauseVfs();
            else pool = await sqlite.installOpfsSAHPoolVfs({
                name: "reaktor-sqlite",
                directory: `.reaktor-sqlite-${name}`,
                initialCapacity: 8,
                clearOnInit: false,
                forceReinitIfPreviouslyFailed: true,
            });
            const free = pool.getCapacity() - pool.getFileCount();
            if (free < Headroom) await pool.addCapacity(Headroom - free);
            const recreated = !pool.getFileNames().includes(`/${name}.sqlite3`);
            database = new pool.OpfsSAHPoolDb(`/${name}.sqlite3`, "c");
            if (recreated) for (const statement of schema) database.exec(statement);
            return;
        } catch (error) {
            try { close(); } catch {}
            if (attempt === OpenAttempts) {
                openInMemory(error?.message || String(error));
                return;
            }
            await new Promise(resolve => setTimeout(resolve, 100 * attempt));
        }
    }
}

function close() {
    if (ephemeralMemory) return;
    try { database?.close(); }
    finally {
        database = undefined;
        if (pool && !pool.isPaused()) pool.pauseVfs();
    }
}

function acquire() {
    clearTimeout(idleTimer);
    idleTimer = undefined;
    if (ephemeralMemory && database) return Promise.resolve();
    if (session && !session.releasing) return session.opened;
    const previous = session ? session.done : Promise.resolve();
    const current = { releasing: false };
    current.opened = new Promise((ready, failed) => {
        const runner = async () => {
            try { await open(); }
            catch (error) { failed(error); return; }
            if (ephemeralMemory) {
                ready();
                return;
            }
            await new Promise(resolve => {
                current.release = resolve;
                ready();
                if (current.releasing) resolve();
            });
            close();
        };
        current.done = previous.then(() =>
            navigator.locks ? navigator.locks.request(lockName, runner) : runner()
        ).catch(() => {});
    });
    current.done.then(() => { if (session === current) session = undefined; });
    session = current;
    handoff?.postMessage(0);
    return current.opened;
}

function release() {
    clearTimeout(idleTimer);
    idleTimer = undefined;
    if (ephemeralMemory) return;
    if (!session || session.releasing) return;
    session.releasing = true;
    session.release?.();
}

async function settle() {
    if (ephemeralMemory || transaction || queued > 0 || !session || session.releasing) return;
    const waiting = navigator.locks
        ? await navigator.locks.query()
            .then(({ pending }) => pending.some(lock => lock.name === lockName), () => false)
        : false;
    if (transaction || queued > 0 || !session || session.releasing) return;
    if (waiting) release();
    else idleTimer = setTimeout(() => { if (!transaction && queued === 0) release(); }, IdleRelease);
}

function execute(message) {
    const columns = [];
    const values = database.exec({
        sql: message.sql,
        bind: (message.params || []).map(value => ArrayBuffer.isView(value)
            ? new Uint8Array(value.buffer, value.byteOffset, value.byteLength) : value),
        rowMode: "array",
        returnValue: "resultRows",
        columnNames: columns,
    });
    if (!message.params?.length && IdempotentSchema.test(message.sql)) schema.add(message.sql);
    return { values: columns.length ? values : [[Number(database.changes())]] };
}

async function run(message) {
    if (transaction) return execute(message);
    await acquire();
    try { return execute(message); }
    catch (error) {
        if (!/SQLITE_(CANTOPEN|IOERR)/.test(error?.message || "")) throw error;
        release();
        await acquire();
        return execute(message);
    }
}

async function begin() {
    if (transaction) throw new Error("A transaction is already open");
    await acquire();
    database.exec("BEGIN TRANSACTION");
    transaction = true;
    return { values: [[0]] };
}

function end(commit) {
    if (!transaction) throw new Error("No transaction is open");
    transaction = false;
    try {
        database.exec(commit ? "COMMIT" : "ROLLBACK");
        return { values: [[0]] };
    } catch (error) {
        release();
        throw error;
    }
}

function handle(message) {
    switch (message.action) {
        case "exec": return run(message);
        case "begin_transaction": return begin();
        case "end_transaction": return end(true);
        case "rollback_transaction": return end(false);
        default: throw new Error(`Unknown SQLDelight action: ${message.action}`);
    }
}

self.onmessage = ({ data }) => {
    queued++;
    pending = pending.then(async () => {
        try { self.postMessage({ id: data.id, results: await handle(data) }); }
        catch (error) { self.postMessage({ id: data.id, error: { name: error?.name, message: error?.message } }); }
        finally {
            queued--;
            await settle().catch(() => {});
        }
    });
};
