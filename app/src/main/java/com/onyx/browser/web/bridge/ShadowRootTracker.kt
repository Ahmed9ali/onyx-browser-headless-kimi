package com.onyx.browser.web.bridge

/**
 * Remembers every shadow root a page creates, from document start, so that automation recording / replay started LATER on the same
 * page (the person taps "Create Automation" after the page loaded) can still reach fields inside CLOSED roots. A closed root cannot be
 * found afterwards: only a script that saw attachShadow() being called holds it. The recorder and the executor share this store
 * (window.__ddgShadow, same shape they build themselves) and take it over when they find it.
 *
 * It only records; it never changes what attachShadow returns, and it is wrapped in a Proxy so the function still looks native.
 * Skipped inside bot-check frames (see [ChallengeFrameGuard]).
 */
object ShadowRootTracker {
    val SCRIPT: String = """
        (function() {
            try {
                if (window.__ddgShadow || !window.Element || !Element.prototype.attachShadow) return;
                var SH = { map: new WeakMap(), closed: new WeakSet(), roots: [], onRoot: null };
                window.__ddgShadow = SH;
                Element.prototype.attachShadow = new Proxy(Element.prototype.attachShadow, {
                    apply: function(target, thisArg, args) {
                        var root = Reflect.apply(target, thisArg, args);
                        try {
                            SH.map.set(thisArg, root);
                            if (args[0] && args[0].mode === 'closed') {
                                SH.closed.add(thisArg);
                                SH.roots.push(root);
                                if (SH.onRoot) SH.onRoot(root);
                            }
                        } catch (_) {}
                        return root;
                    }
                });
            } catch (_) {}
        })();
    """.trimIndent()
}
