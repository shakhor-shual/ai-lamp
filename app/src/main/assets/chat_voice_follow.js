(function (chatId, origin, catchUp) {
    if (location.origin !== origin) return;

    const matchesChat = () => {
        const match = /^#\/(chat|temporary)\/([^/?#]+)/.exec(location.hash);
        if (!match) return false;
        try {
            return decodeURIComponent(match[2]).replace(/^websocket:/, "") === chatId;
        } catch {
            return false;
        }
    };
    if (catchUp && !matchesChat()) return;

    const existing = window.aiLampVoiceFollow;
    if (existing && existing.chatId === chatId) {
        if (existing.stopTimer) clearTimeout(existing.stopTimer);
        existing.stopTimer = catchUp ? setTimeout(existing.stop, 1500) : 0;
        existing.schedule();
        return;
    }
    if (!chatId) {
        // The socket completion can arrive before WebUI commits the last tokens.
        if (existing && !existing.stopTimer) {
            existing.stopTimer = setTimeout(existing.stop, 500);
        }
        return;
    }
    existing?.stop();

    const follow = { chatId, stopTimer: 0 };
    window.aiLampVoiceFollow = follow;
    let frame = 0;
    const observer = new MutationObserver(schedule);
    function stop() {
        observer.disconnect();
        window.removeEventListener("hashchange", schedule);
        if (frame) cancelAnimationFrame(frame);
        if (follow.stopTimer) clearTimeout(follow.stopTimer);
        if (window.aiLampVoiceFollow === follow) delete window.aiLampVoiceFollow;
    }
    follow.stop = stop;
    follow.schedule = schedule;
    function schedule() {
        if (frame || !matchesChat()) return;
        frame = requestAnimationFrame(() => {
            frame = 0;
            if (!matchesChat()) return;
            const region = document.querySelector('[data-testid="thread-message-region"]');
            const viewport = region?.closest(".thread-viewport-frame");
            const scroller = [region, viewport].find(node => node && node.clientHeight > 0 &&
                node.scrollHeight > node.clientHeight &&
                /^(auto|scroll)$/.test(getComputedStyle(node).overflowY));
            if (scroller) scroller.scrollTop = scroller.scrollHeight;
        });
    }
    observer.observe(document.body, { childList: true, subtree: true, characterData: true });
    window.addEventListener("hashchange", schedule);
    if (catchUp) follow.stopTimer = setTimeout(stop, 1500);
    schedule();
})
