const Wake = "reaktor-work";
const AnswerWithin = 25_000;

function ask(page) {
    return new Promise((resolve, reject) => {
        const channel = new MessageChannel();
        const timer = setTimeout(() => reject(new Error("The page did not drain in time")), AnswerWithin);
        channel.port1.onmessage = ({ data }) => {
            clearTimeout(timer);
            if (data === "drained") resolve();
            else reject(new Error(String(data)));
        };
        page.postMessage({ type: Wake }, [channel.port2]);
    });
}

async function relay() {
    const pages = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    if (pages.length === 0) throw new Error("No open page can drain Reaktor work");
    await Promise.any(pages.map(ask));
}

function resolveNotificationUrl(data) {
    const raw = data && (data.url || data.route || data.link);
    if (typeof raw !== "string" || !raw.trim()) return self.location.origin + "/";
    try {
        const resolved = new URL(raw.trim(), self.location.origin);
        return resolved.origin === self.location.origin ? resolved.href : self.location.origin + "/";
    } catch {
        return self.location.origin + "/";
    }
}

async function openNotificationTarget(notification) {
    const data = notification?.data && typeof notification.data === "object" ? notification.data : {};
    const targetUrl = resolveNotificationUrl(data);
    const pages = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    const sameOrigin = pages.filter(page => {
        try {
            return new URL(page.url).origin === self.location.origin;
        } catch {
            return false;
        }
    });
    const focused = sameOrigin.find(page => page.focused) || sameOrigin[0];
    if (focused) {
        focused.postMessage({ type: "reaktor-notification-click", url: targetUrl, data });
        if ("focus" in focused) await focused.focus();
        return;
    }
    if (self.clients.openWindow) await self.clients.openWindow(targetUrl);
}

self.addEventListener("sync", event => { if (event.tag === Wake) event.waitUntil(relay()); });
self.addEventListener("periodicsync", event => { if (event.tag === Wake) event.waitUntil(relay()); });
self.addEventListener("push", event => { if (event.data?.text() === Wake) event.waitUntil(relay()); });
self.addEventListener("notificationclick", event => {
    event.notification.close();
    event.waitUntil(openNotificationTarget(event.notification));
});
