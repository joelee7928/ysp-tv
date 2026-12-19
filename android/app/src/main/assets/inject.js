/*
 * 央视频 TV 版 —— 注入脚本
 * ------------------------------------------------------------------
 * 目标：
 *   1. 页面上只留下播放画面，播放器钉成全屏，其余部分全部清掉
 *   2. 登录弹窗 / 下载横幅 / 右侧节目单等浮层一律清除
 *   3. 换台时让播放器组件自己重新加载，页面本身不刷新
 *   4. 把「正在播」和播放状态回报给原生层
 *
 * 判定原则（刻意为之）：**不依赖任何 class 名**。
 *   网页的 class 随时会改，这里全部按「节点在不在播放器路径上」
 *   「位置」和「面积」来判断。全部代码 ES5 风格，兼容老内核。
 * ------------------------------------------------------------------
 */
(function () {
    'use strict';

    if (window.__YSPTV) {
        try { window.__YSPTV.rescan(); } catch (e) {}
        return;
    }

    /* ================= 常量 ================= */

    var HIDDEN_ATTR = 'data-ysptv-hidden';
    var MIN_CHROME = 60;              // 播放判定所需最低要求，不做版本分支，仅记录

    /* ================= 状态 ================= */

    var S = {
        video: null,          // 当前认定的播放器元素
        chanIndex: -1,
        chanPid: '',
        switching: false,     // 换台进行中
        switchVer: 0,         // 换台前的 mediaVer
        switchKey: '',        // 换台前的视频源标识
        switchVideo: null,    // 换台前的 video 元素
        mediaVer: 0,          // 播放器重新加载源的次数
        lastTime: -1,
        playTicks: 0,
        nowText: '',          // 从网页里读到的「正在播」
        nowAt: 0,
        pausedSince: 0,
        hidden: [],
        lastDeep: 0
    };

    /* ================= 小工具 ================= */

    function bridge(fn, arg) {
        try {
            if (window.AndroidTV && typeof window.AndroidTV[fn] === 'function') {
                window.AndroidTV[fn](arg);
            }
        } catch (e) {}
    }

    function qs(url, key) {
        var m = new RegExp('[?&]' + key + '=([^&#]*)').exec(url || '');
        return m ? decodeURIComponent(m[1]) : '';
    }

    function isOurs(el) {
        if (!el || el.nodeType !== 1) return false;
        try {
            return el.id === '__ysptv_style' || !!el.getAttribute('data-ysptv');
        } catch (e) { return false; }
    }

    var Z = 2147483000;

    function isPlayerPath(el) {
        var v = S.video;
        while (v) {
            if (v === el) return true;
            v = v.parentNode;
        }
        return false;
    }

    function area(r) {
        return Math.max(0, r.width) * Math.max(0, r.height);
    }

    /* ================= 隐藏 / 恢复 ================= */

    function hideEl(el, why) {
        if (!el || el.nodeType !== 1) return;
        if (el === document.documentElement || el === document.body) return;
        if (el.tagName === 'SCRIPT' || el.tagName === 'STYLE' || el.tagName === 'LINK') return;
        if (isOurs(el) || isPlayerPath(el)) return;
        if (el.__yspHidden) return;
        try {
            el.style.setProperty('display', 'none', 'important');
            el.setAttribute(HIDDEN_ATTR, why || '1');
            el.__yspHidden = true;
            S.hidden.push(el);
        } catch (e) {}
    }

    /* ================= 找播放器 ================= */

    function score(v) {
        var r;
        try { r = v.getBoundingClientRect(); } catch (e) { r = { width: 0, height: 0 }; }
        var a = area(r);
        var nat = (v.videoWidth || 0) * (v.videoHeight || 0);
        var s = Math.max(a, 1) * (nat > 0 ? 4 : 1);
        if (!v.paused && !v.ended) s *= 3;
        if (v.readyState >= 2) s *= 2;
        return s;
    }

    function findVideo() {
        var vs = document.getElementsByTagName('video');
        var best = null, bestS = -1;
        for (var i = 0; i < vs.length; i++) {
            var s = score(vs[i]);
            if (s > bestS) { bestS = s; best = vs[i]; }
        }
        return best;
    }

    function attachMedia(v) {
        if (!v || v.__yspBound) return;
        v.__yspBound = true;
        var bump = function () { S.mediaVer++; };
        var evs = ['loadstart', 'emptied', 'loadedmetadata'];
        for (var i = 0; i < evs.length; i++) {
            v.addEventListener(evs[i], bump, true);
        }
    }

    /* ================= 钉住播放器 ================= */

    function pin(v) {
        var s = v.style;
        s.setProperty('position', 'fixed', 'important');
        s.setProperty('left', '0', 'important');
        s.setProperty('top', '0', 'important');
        s.setProperty('right', 'auto', 'important');
        s.setProperty('bottom', 'auto', 'important');
        s.setProperty('width', '100vw', 'important');
        s.setProperty('height', '100vh', 'important');
        s.setProperty('min-width', '0', 'important');
        s.setProperty('min-height', '0', 'important');
        s.setProperty('max-width', 'none', 'important');
        s.setProperty('max-height', 'none', 'important');
        s.setProperty('margin', '0', 'important');
        s.setProperty('padding', '0', 'important');
        s.setProperty('border', '0', 'important');
        s.setProperty('transform', 'none', 'important');
        s.setProperty('object-fit', 'contain', 'important');
        s.setProperty('background-color', '#000', 'important');
        s.setProperty('z-index', String(Z + 1), 'important');
        s.setProperty('visibility', 'visible', 'important');
        s.setProperty('opacity', '1', 'important');
        s.setProperty('display', 'block', 'important');
        // 注意：这里刻意不设 pointer-events:none。
        // 一旦设为 none，document.elementsFromPoint 就看不到播放器了，
        // 下面「谁压住了画面」的判定会失效。
        unlockAncestors(v);
    }

    /**
     * 解除祖先上的「层叠上下文 / 裁剪」，否则 position:fixed 会被困在
     * 祖先的包含块里，画面就不会真的铺满屏幕。
     */
    function unlockAncestors(v) {
        var p = v.parentNode, guard = 0;
        while (p && p.nodeType === 1 && p !== document.documentElement && guard++ < 40) {
            try {
                var s = p.style;
                s.setProperty('transform', 'none', 'important');
                s.setProperty('filter', 'none', 'important');
                s.setProperty('backdrop-filter', 'none', 'important');
                s.setProperty('perspective', 'none', 'important');
                s.setProperty('contain', 'none', 'important');
                s.setProperty('will-change', 'auto', 'important');
                s.setProperty('opacity', '1', 'important');
                s.setProperty('clip-path', 'none', 'important');
                s.setProperty('-webkit-mask', 'none', 'important');
                s.setProperty('mask', 'none', 'important');
                s.setProperty('overflow', 'visible', 'important');
                s.setProperty('z-index', 'auto', 'important');
                s.setProperty('isolation', 'auto', 'important');
            } catch (e) {}
            p = p.parentNode;
        }
    }

    /* ================= 清理页面其余部分 ================= */

    /**
     * 结构性清理：从 body 一路走到播放器，路径之外的兄弟节点全部隐藏。
     * 这样顶栏、右侧节目单、底部推荐、挂在 body 上的弹窗会一起消失，
     * 而且完全不需要知道它们叫什么 class。
     */
    function hideOffPath() {
        var v = S.video;
        if (!v) return;
        var node = v, guard = 0;
        while (node && node !== document.body && node.parentNode && guard++ < 60) {
            var parent = node.parentNode;
            var kids = parent.children;
            if (kids) {
                for (var i = 0; i < kids.length; i++) {
                    if (kids[i] !== node) hideEl(kids[i], 'sibling');
                }
            }
            node = parent;
        }
    }

    /**
     * 浮层清理（按位置 + 面积）。
     *
     * hideOffPath() 已经按 DOM 结构把播放器路径之外的东西全清了，
     * 真正的浮层（登录弹窗 / 下载横幅 / 右侧节目单）本该在那里就被干掉。
     * 这里再做一遍纯几何扫描，只针对「定位过、面积够大、且压在画面中央
     * 或贴边横贯全屏」的节点，作为结构性清理的兜底。
     */
    function sweepFloats() {
        if (!document.body) return;
        var vw = window.innerWidth, vh = window.innerHeight;
        var minArea = vw * vh * 0.045;
        var all = document.body.getElementsByTagName('*');
        var n = all.length > 1500 ? 1500 : all.length;

        for (var i = 0; i < n; i++) {
            var el = all[i];
            if (el.__yspHidden || isOurs(el) || isPlayerPath(el)) continue;
            var tag = el.tagName;
            if (tag === 'VIDEO' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' ||
                tag === 'HEAD' || tag === 'META') continue;

            // 先做便宜的面积判断，再问计算样式，避免在电视盒子上把主线程拖死
            var r;
            try { r = el.getBoundingClientRect(); } catch (e) { continue; }
            if (r.width <= 0 || r.height <= 0) continue;
            if (area(r) < minArea) continue;

            var cs;
            try { cs = window.getComputedStyle(el); } catch (e2) { continue; }
            if (!cs) continue;
            var pos = cs.position;
            if (pos !== 'fixed' && pos !== 'absolute') continue;
            if (cs.display === 'none' || cs.visibility === 'hidden') continue;
            if (parseFloat(cs.opacity || '1') < 0.05) continue;

            // 压住画面中心？
            var coversCenter = r.left < vw * 0.78 && r.right > vw * 0.22 &&
                               r.top < vh * 0.78 && r.bottom > vh * 0.22;
            // 或者是一条横贯屏幕、贴着上下边缘的横幅
            var wideBand = r.width >= vw * 0.5 &&
                           (r.top <= vh * 0.14 || r.bottom >= vh * 0.86);

            if (coversCenter || wideBand) hideEl(el, 'float');
        }
    }

    /**
     * 兜底校验：在屏幕上取若干采样点，看谁压在播放器上面。
     * 这比任何选择器都可靠 —— 不管浮层是弹窗、横幅还是侧栏，
     * 只要它盖住了画面，就会被抓住。全部按「位置 + 面积」判断。
     */
    function sweepAbove() {
        if (!document.elementsFromPoint || !S.video) return;
        var vw = window.innerWidth, vh = window.innerHeight;
        var minArea = vw * vh * 0.03;
        var pts = [
            [0.50, 0.50], [0.20, 0.20], [0.80, 0.20], [0.20, 0.80], [0.80, 0.80],
            [0.50, 0.06], [0.50, 0.94], [0.04, 0.50], [0.96, 0.50]
        ];
        for (var i = 0; i < pts.length; i++) {
            var stack;
            try { stack = document.elementsFromPoint(vw * pts[i][0], vh * pts[i][1]); }
            catch (e) { continue; }
            for (var j = 0; j < stack.length; j++) {
                var el = stack[j];
                if (el === S.video || isPlayerPath(el) || isOurs(el)) break; // 到底了，下面的都在播放器后面
                var r;
                try { r = el.getBoundingClientRect(); } catch (e2) { continue; }
                if (area(r) < minArea) continue;
                hideEl(el, 'above');
            }
        }
    }

    /* ================= 从网页里读「正在播」 ================= */

    function looksLikeTime(t) {
        return /^\d{1,2}:\d{2}$/.test(t);
    }

    function looksLikeName(t) {
        if (!t) return false;
        t = t.replace(/\s+/g, ' ').trim();
        if (t.length < 2 || t.length > 60) return false;
        if (looksLikeTime(t)) return false;
        if (/^[\d\s:：\-—–.、]+$/.test(t)) return false;
        return /[\u4e00-\u9fa5A-Za-z]/.test(t);
    }

    /** 在一个节点附近找节目名：往后看兄弟，再往上找两层的后继兄弟。 */
    function nameNear(el) {
        var node = el, up = 0;
        while (node && up < 4) {
            var sib = node.nextElementSibling;
            var hop = 0;
            while (sib && hop < 3) {
                var cs2;
                try { cs2 = window.getComputedStyle(sib); } catch (e) { cs2 = null; }
                if (cs2 && cs2.display !== 'none') {
                    var t = (sib.textContent || '').replace(/\s+/g, ' ').trim();
                    if (looksLikeName(t)) return t;
                }
                sib = sib.nextElementSibling;
                hop++;
            }
            node = node.parentNode;
            up++;
            if (node === document.body || !node) break;
        }
        return '';
    }

    /**
     * 网页侧栏的节目单是「时间 + 节目名」成对出现的，
     * 找出「时间 <= 现在」里最晚的那一条，就是正在播的栏目。
     * 只要 EPG 拿不到才会用到，属于兜底路径。
     */
    function readNowPlaying() {
        var nowD = new Date();
        var cur = nowD.getHours() * 60 + nowD.getMinutes();
        var bestMin = -1, best = '';

        var nodes = document.querySelectorAll('span, div, p, em, i, b, strong, li');
        var n = nodes.length > 6000 ? 6000 : nodes.length;
        for (var i = 0; i < n; i++) {
            var el = nodes[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').trim();
            if (!looksLikeTime(t)) continue;
            var hp = t.split(':');
            var mins = parseInt(hp[0], 10) * 60 + parseInt(hp[1], 10);
            if (mins > cur || mins < bestMin) continue;
            var nm = nameNear(el);
            if (!nm) continue;
            bestMin = mins;
            best = nm;
        }

        if (!best) best = readNowPlayingLabel();
        return best;
    }

    /** 再加一层兜底：找「正在播出 / 正在直播」之类的标签，取它旁边或后面的文字。 */
    function readNowPlayingLabel() {
        var nodes = document.querySelectorAll('span, div, p, em, i, b, strong');
        var n = nodes.length > 6000 ? 6000 : nodes.length;
        for (var i = 0; i < n; i++) {
            var el = nodes[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').replace(/\s+/g, ' ').trim();
            if (t === '正在播出' || t === '正在直播' || t === '正在播放' || t === '直播中') {
                var p = el.parentNode, up = 0;
                while (p && up < 3) {
                    var txt = (p.textContent || '').replace(/\s+/g, ' ').replace(t, '').trim();
                    if (looksLikeName(txt)) return txt;
                    p = p.parentNode;
                    up++;
                }
            }
        }
        return '';
    }

    /* ================= 自动起播 ================= */

    function tryPlay() {
        var v = S.video;
        if (!v || !v.paused) { S.pausedSince = 0; return; }
        if (!S.pausedSince) { S.pausedSince = Date.now(); return; }
        if (Date.now() - S.pausedSince < 2500) return;

        try {
            v.muted = false;
            var p = v.play();
            if (p && p.catch) p.catch(function () {});
        } catch (e) {}

        // 有些播放器要用户点一下封面才起播：在画面中心派发一次真实点击
        try { clickAtCenter(v); } catch (e) {}
        S.pausedSince = Date.now();
    }

    function clickAtCenter(target) {
        var r = target.getBoundingClientRect();
        var x = r.left + r.width / 2;
        var y = r.top + r.height / 2;
        var el = document.elementFromPoint(x, y) || target;
        var opts = { bubbles: true, cancelable: true, clientX: x, clientY: y, view: window };
        var types = ['mousedown', 'mouseup', 'click'];
        for (var i = 0; i < types.length; i++) {
            var ev;
            try { ev = new MouseEvent(types[i], opts); }
            catch (e) {
                ev = document.createEvent('MouseEvents');
                ev.initMouseEvent(types[i], true, true, window, 0, x, y, x, y, false, false, false, false, 0, null);
            }
            try { el.dispatchEvent(ev); } catch (e2) {}
        }
    }

    /* ================= 播放状态 ================= */

    function isPlaying() {
        var v = S.video;
        if (!v) return false;
        if (v.paused || v.ended) return false;
        if (v.readyState < 2) return false;
        if (!(v.currentTime > 0.2)) return false;
        return true;
    }

    function videoKey() {
        var v = S.video;
        if (!v) return '';
        try { return v.currentSrc || v.src || ''; } catch (e) { return ''; }
    }

    /** 播放器是否真的重新加载了片源（换台成功的判据）。 */
    function reloadedSince(snap) {
        if (!S.video) return false;
        if (S.video !== snap.video) return true;      // video 元素被换掉了
        if (S.mediaVer > snap.ver) return true;       // 触发了 loadstart / emptied / loadedmetadata
        if (videoKey() !== snap.key) return true;     // 源地址变了
        return false;
    }

    function snapshot() {
        return { video: S.video, ver: S.mediaVer, key: videoKey() };
    }

    /* ================= 换台 ================= */

    function hardNav(url) {
        try {
            document.documentElement.style.setProperty('background-color', '#000', 'important');
            if (document.body) document.body.style.setProperty('background-color', '#000', 'important');
        } catch (e) {}
        try {
            // 地址已经等于目标（比如软换台失败后的重试），直接 reload，否则 replace
            var same = location.href.split('#')[0] === url.split('#')[0];
            if (same) location.reload();
            else location.replace(url);
        } catch (e2) {
            try { location.href = url; } catch (e3) {}
        }
    }

    /**
     * 点击站点自己的频道项。
     *
     * 实测结论：这个页面是 Vue2 + vue-router(history) 的 SPA，
     *   - history.pushState + popstate  → 会把播放器拆掉却不重建，页面直接白屏；
     *   - 直接 router.push 改 pid      → 页面进入「请求数据错误」状态，播放器也不重建；
     *   - 只有点它自己的频道入口，才是站内正常的换台路径（组件重新挂载、文档不动）。
     *
     * 这里按**可见文本**精确匹配频道名来找入口，同样不依赖 class 名。
     */
    function clickChannelItem(labels) {
        if (!labels || !labels.length) return false;
        var all = document.querySelectorAll('*');
        var n = all.length > 15000 ? 15000 : all.length;
        var best = null, bestPointer = false;

        for (var i = 0; i < n; i++) {
            var el = all[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').trim();
            if (!t) continue;
            var hit = false;
            for (var k = 0; k < labels.length; k++) {
                if (t === labels[k]) { hit = true; break; }
            }
            if (!hit) continue;

            // 更偏好「有 pointer 光标祖先」的那种，也就是真正的可点频道块
            var c = el, up = 0, pointer = false;
            while (c.parentElement && up < 5) {
                try { if (window.getComputedStyle(c).cursor === 'pointer') { pointer = true; break; } } catch (e) {}
                c = c.parentElement; up++;
            }
            if (pointer) { best = el; bestPointer = true; }        // pointer 的直接采纳，后面不再覆盖
            else if (!bestPointer && !best) best = el;
        }
        if (!best) return false;

        var r;
        try { r = best.getBoundingClientRect(); } catch (e2) { r = { left: 0, top: 0, width: 0, height: 0 }; }
        var px = Math.round(r.left + r.width / 2), py = Math.round(r.top + r.height / 2);
        var types = ['mouseenter', 'mouseover', 'mousedown', 'mouseup', 'click'];
        for (var j = 0; j < types.length; j++) {
            var ev;
            try {
                ev = new MouseEvent(types[j], {
                    bubbles: true, cancelable: true, view: window, clientX: px, clientY: py
                });
            } catch (e3) {
                ev = document.createEvent('MouseEvents');
                ev.initMouseEvent(types[j], true, true, window, 0, px, py, px, py,
                        false, false, false, false, 0, null);
            }
            try { best.dispatchEvent(ev); } catch (e4) {}
        }
        return true;
    }

    /** 软换台之后盯一会儿；播放器没重新加载就退回整页跳转。 */
    function verifyOrFallback(url, snap, budgetMs) {
        var t0 = Date.now();
        var timer = setInterval(function () {
            if (!S.switching || reloadedSince(snap) || Date.now() - t0 > budgetMs) {
                clearInterval(timer);
                if (!reloadedSince(snap)) hardNav(url);
            }
        }, 250);
    }

    /**
     * 换台入口。原生层会把 url 和该频道在站内频道栏里的候选名字一起传过来。
     *
     * 三级策略：
     *   1. 点站点自己的频道项（文档不刷新，播放器组件重新挂载）—— 最快，也是正路
     *   2. 站点要是暴露了换台钩子，用它
     *   3. 整页跳转兜底 —— 此时原生层黑幕盖满全屏，用户看不到网页原貌闪一下
     */
    function go(url, labels) {
        var pid = qs(url, 'pid');
        var here = qs(location.href, 'pid');

        S.switching = true;
        var snap = snapshot();
        S.switchVideo = snap.video;
        S.switchVer = snap.ver;
        S.switchKey = snap.key;
        S.playTicks = 0;

        if (pid && here === pid) {
            hardNav(url);                 // 同一个台（多半是失败后重试）
            return 'RETRY';
        }

        if (clickChannelItem(labels)) {
            verifyOrFallback(url, snap, 3400);
            return 'CLICK';
        }

        var hooked = false;
        if (typeof window.__yspSwitchToChannel === 'function') {
            try { hooked = window.__yspSwitchToChannel(pid) !== false; } catch (e) {}
        }
        if (hooked) {
            verifyOrFallback(url, snap, 2600);
            return 'HOOK';
        }

        hardNav(url);
        return 'HARD';
    }

    /* ================= 扫描主循环 ================= */

    function scan(deep) {
        var v = findVideo();
        if (v && v !== S.video) {
            S.video = v;
            attachMedia(v);
            S.playTicks = 0;
            S.lastTime = -1;
        }
        if (!S.video) return;

        pin(S.video);
        hideOffPath();
        sweepAbove();

        var now = Date.now();
        if (deep || now - S.lastDeep > 8000) {
            S.lastDeep = now;
            sweepFloats();
        }
    }

    /* ================= 心跳 ================= */

    var lastNowAt = 0;

    function tick() {
        try { scan(false); } catch (e) {}

        var v = S.video;
        var playing = false;

        if (v) {
            var t = v.currentTime;
            if (isPlaying()) {
                if (S.lastTime >= 0 && t !== S.lastTime) S.playTicks++;
                else S.playTicks = 0;
                playing = S.playTicks >= 2;   // 连续推进约 1 秒才算「画面稳定出来了」
            } else {
                S.playTicks = 0;
            }
            S.lastTime = t;
            tryPlay();
        }

        // 换台期间：只有播放器确实换了源，才承认画面就绪
        if (S.switching) {
            var snap = { video: S.switchVideo, ver: S.switchVer, key: S.switchKey };
            if (!playing || !reloadedSince(snap)) playing = false;
            else S.switching = false;
        }

        // 每 5 秒从网页里读一次「正在播」
        var nowMs = Date.now();
        if (nowMs - lastNowAt > 5000) {
            lastNowAt = nowMs;
            try {
                var t2 = readNowPlaying();
                if (t2) S.nowText = t2;
            } catch (e2) {}
        }

        report(playing);
    }

    function report(playing) {
        try {
            if (window.AndroidTV && typeof window.AndroidTV.onState === 'function') {
                var v = S.video;
                window.AndroidTV.onState(JSON.stringify({
                    playing: !!playing,
                    switching: !!S.switching,
                    now: S.nowText || '',
                    url: String(location.href).slice(0, 300),
                    idx: S.chanIndex,
                    // 播放器是不是已经在加载了 —— 原生层用它区分「在缓冲」和「彻底没动静」
                    readyState: v ? v.readyState : -1,
                    hasSrc: !!(v && (v.currentSrc || v.src)),
                    err: v && v.error ? v.error.code : 0
                }));
            }
        } catch (e) {}
    }

    /* ================= 页面基础样式 ================= */

    function baseStyle() {
        if (document.getElementById('__ysptv_style')) return;
        var st = document.createElement('style');
        st.id = '__ysptv_style';
        st.setAttribute('data-ysptv', '1');
        st.textContent =
            'html,body{background-color:#000 !important;margin:0 !important;' +
            'padding:0 !important;overflow:hidden !important;}' +
            'video{background-color:#000 !important;}';
        var host = document.head || document.documentElement;
        if (host) host.appendChild(st);
    }

    /* ================= 启动 ================= */

    function boot() {
        baseStyle();
        try { scan(true); } catch (e) {}
        if (window.MutationObserver) {
            var pending = false;
            var mo = new MutationObserver(function () {
                if (pending) return;
                pending = true;
                setTimeout(function () { pending = false; try { scan(false); } catch (e) {} }, 400);
            });
            try {
                mo.observe(document.documentElement, { childList: true, subtree: true });
            } catch (e) {}
        }
    }

    /* ================= 对外接口（原生层调用） ================= */

    window.__YSPTV = {
        version: 1,
        minChrome: MIN_CHROME,

        /** 原生注入后同步当前频道。 */
        setChannel: function (index, pid) {
            S.chanIndex = index;
            S.chanPid = pid;
            return true;
        },

        /** 换台。labels 是该台在站内频道栏里的候选名字。返回 'CLICK' / 'HOOK' / 'HARD' / 'RETRY'。 */
        go: function (url, labels) {
            try { return go(url, labels); } catch (e) { return 'ERR'; }
        },

        /** 回看：按节目名/开始时间在页面节目单里找可点项并点击。 */
        replay: function (name, start) {
            try {
                var all = document.querySelectorAll('*');
                var n = all.length > 20000 ? 20000 : all.length;
                var best = null;
                for (var i = 0; i < n; i++) {
                    var el = all[i];
                    if (el.children && el.children.length > 0) continue;
                    var t = (el.textContent || '').trim();
                    if (t !== name && t.indexOf(name) < 0) continue;
                    var c = el, up = 0, pointer = false, hasStart = !start;
                    while (c && up < 6) {
                        try { if (window.getComputedStyle(c).cursor === 'pointer') pointer = true; } catch (e) {}
                        if (start && (c.textContent || '').indexOf(start) >= 0) hasStart = true;
                        c = c.parentElement; up++;
                    }
                    if (pointer && hasStart) { best = el; break; }
                    if (!best && hasStart) best = el;
                }
                if (!best) return 'NOTFOUND';
                var target = best, up2 = 0;
                while (target.parentElement && up2 < 4) {
                    try { if (window.getComputedStyle(target).cursor === 'pointer') break; } catch (e) {}
                    target = target.parentElement; up2++;
                }
                var r = target.getBoundingClientRect();
                var px = Math.round(r.left + r.width / 2), py = Math.round(r.top + r.height / 2);
                var types = ['mouseenter','mouseover','mousedown','mouseup','click'];
                for (var j = 0; j < types.length; j++) {
                    try { target.dispatchEvent(new MouseEvent(types[j],
                        {bubbles:true,cancelable:true,view:window,clientX:px,clientY:py})); } catch (e) {}
                }
                return 'CLICK';
            } catch (e) { return 'ERR'; }
        },

        /** 强制重扫一遍。 */
        rescan: function () {
            try { scan(true); } catch (e) {}
            return true;
        },

        /** 只清浮层，不动播放器。 */
        clean: function () {
            try {
                hideOffPath();
                sweepAbove();
                sweepFloats();
            } catch (e) {}
            return true;
        },

        state: function () {
            return JSON.stringify({
                hasVideo: !!S.video,
                playing: isPlaying(),
                switching: S.switching,
                readyState: S.video ? S.video.readyState : -1,
                currentTime: S.video ? S.video.currentTime : -1,
                now: S.nowText,
                hidden: S.hidden.length,
                url: String(location.href).slice(0, 300)
            });
        }
    };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot, false);
    }
    boot();
    setTimeout(boot, 300);
    setTimeout(function () { try { scan(true); } catch (e) {} }, 1200);

    bridge('log', 'inject ready');

    setInterval(tick, 500);
})();
