// Read the page in DOM order. Never execute strings from reader configuration.
(function (resetScroll) {
    const absolute = (value) => {
        if (!value || value.length > 8192) return "";
        try {
            const url = new URL(value, document.baseURI);
            return url.protocol === "https:" && !url.username && !url.password ? url.href : "";
        } catch (_) { return ""; }
    };
    const title = document.title.slice(0, 150);
    const result = { title, images: [], next: "", end: true, indexed: false };
    if (document.readyState === "loading") return null;
    // ReadManga often mounts only the current page. Read the ordered page
    // descriptors of the chapter already delivered to the reader instead.
    if (/(^|\.)readmanga\.[a-z.]+$/i.test(location.hostname)) {
        for (const script of document.scripts) {
            const source = script.textContent;
            const start = source.search(/\brm_h\.(?:readerInit|readerDoInit|init)\s*\(/);
            if (start < 0 || source.length > 2000000) continue;
            const stop = source.indexOf(");", start);
            const block = source.slice(start, stop < 0 ? undefined : stop);
            const tuple = /\[\s*['"]([^'"\n]*)['"]\s*,\s*['"]([^'"\n]*)['"]\s*,\s*['"]([^'"\n]*)['"]/g;
            let row;
            while ((row = tuple.exec(block)) !== null) {
                const [host, prefix, path] = row.slice(1).map(s =>
                    s.replace(/\\\//g, "/").replace(/\\u0026/gi, "&"));
                if (!path || !/\.(?:jpe?g|png|webp)(?:[?#]|$)/i.test(path)) continue;
                let address = prefix + host + path;
                if (/^(?:https:)?\/\//i.test(path)) address = path;
                else if (/^(?:https:)?\/\//i.test(host)) address = host + path;
                else if (!prefix && path.startsWith("/static/")) address = path;
                const image = absolute(address);
                if (!image) return { error: "unsupported" };
                // This CDN serves the picture at its path. The reader's extra
                // query yields HTTP 300. Keep all other hosts' URLs intact.
                const picture = new URL(image);
                if (picture.host === "rm.one-way.work") {
                    picture.search = "";
                    picture.hash = "";
                }
                result.images.push(picture.href);
                if (result.images.length > 500) return { error: "limit" };
            }
            if (result.images.length) {
                result.indexed = true;
                return result;
            }
        }
    }

    const reader = "#readerarea, #reader, #comic, #manga-reader, #chapter-images, #_imageList, " +
        ".reading-content, .chapter-content, .chapter-images, .reader-pages, .comic-page, " +
        ".page-break, .manga-page, .reader-image, .wp-manga-chapter-img, ._images";
    const inside = [], large = [];
    for (const img of document.images) {
        const marked = img.closest(reader);
        if (!marked && img.closest("header, footer, nav, aside, [role=banner], [aria-hidden=true]")) continue;
        const media = img.getAttribute("data-original") || img.getAttribute("data-lazy-src") ||
            img.getAttribute("data-src") || img.getAttribute("data-url") || img.currentSrc || img.src;
        const address = absolute(media) || absolute(img.currentSrc || img.src);
        if (!address || /\.(gif|svg|ico)(?:[?#]|$)/i.test(address)) continue;
        const width = Math.max(img.naturalWidth, img.width);
        const height = Math.max(img.naturalHeight, img.height);
        if (marked && (!width || !height || width >= 160 || height >= 200 || media !== img.src))
            inside.push(address);
        else if (!marked && width >= 260 && height >= 240)
            large.push(address);
        if (inside.length > 500) return { error: "limit" };
    }
    result.images = inside.length ? inside : large;
    if (result.images.length > 500) return { error: "limit" };

    const explicit = Array.from(document.querySelectorAll("a[rel~=next], a.next-page, a#next-page, a[aria-label='Next page']"));
    const fallback = Array.from(document.links).filter(a => /^(далее|следующая страница|впер[её]д|next( page)?|›|→)$/i.test(a.textContent.trim()));
    const currentPage = new URL(location.href);
    currentPage.hash = "";
    // The first apparent "next" may be a chapter, an ad, or a fragment in the
    // current page. Reject it locally and continue looking for a valid page link.
    for (const next of new Set([...explicit, ...fallback])) {
        if (/глав[ауые]|chapter|episode|том\s/i.test(next.textContent + " " + next.title + " " + (next.getAttribute("aria-label") || ""))) continue;
        const href = absolute(next.href);
        if (!href) continue;
        const destination = new URL(href);
        destination.hash = "";
        if (destination.origin !== currentPage.origin || destination.href === currentPage.href) continue;
        result.next = destination.href;
        break;
    }
    const area = document.querySelector(reader);
    let scroller = document.scrollingElement || document.documentElement;
    for (let p = area; p && p !== document.body; p = p.parentElement) {
        if (p.clientHeight > 120 && p.scrollHeight > p.clientHeight + 10 &&
            /scroll|auto/.test(getComputedStyle(p).overflowY)) { scroller = p; break; }
    }
    if (resetScroll && scroller.scrollTop > 0) {
        scroller.scrollTop = 0;
        return null;
    }
    const top = scroller.scrollTop;
    result.end = top + scroller.clientHeight >= scroller.scrollHeight - 4;
    if (!result.end) {
        scroller.scrollTop = top + Math.max(100, scroller.clientHeight * 0.9);
        // Quirks-mode documents can report a scroll range even at the last pixel.
        result.end = scroller.scrollTop <= top;
    }
    return result;
})
