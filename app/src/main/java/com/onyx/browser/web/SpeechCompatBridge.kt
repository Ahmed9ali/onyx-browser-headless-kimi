package com.onyx.browser.web

/**
 * Android WebView has no Web Speech Synthesis API, so a page that reads `speechSynthesis` without checking stops with
 * "ReferenceError: speechSynthesis is not defined". This document-start script adds the API with what is true here:
 * no voices, and speak() answers with an "error" event. It does nothing where the engine already has the API.
 */
object SpeechCompatBridge {
    val script: String = """
        (function () {
          try {
            if ('speechSynthesis' in window) return;
            class SpeechSynthesisUtterance extends EventTarget {
              constructor(text) {
                super();
                this.text = text === undefined ? '' : String(text);
                this.lang = ''; this.voice = null; this.volume = 1; this.rate = 1; this.pitch = 1;
                this.onstart = this.onend = this.onerror = this.onpause = this.onresume = this.onmark = this.onboundary = null;
              }
            }
            class SpeechSynthesis extends EventTarget {
              constructor() { super(); this.onvoiceschanged = null; }
              get speaking() { return false; }
              get pending() { return false; }
              get paused() { return false; }
              getVoices() { return []; }
              speak(utterance) {
                setTimeout(function () {
                  if (!utterance || !utterance.dispatchEvent) return;
                  var e = new Event('error');
                  e.error = 'synthesis-unavailable';
                  utterance.dispatchEvent(e);
                  if (typeof utterance.onerror === 'function') utterance.onerror(e);
                }, 0);
              }
              cancel() {}
              pause() {}
              resume() {}
            }
            var synth = new SpeechSynthesis();
            var add = function (name, value) { Object.defineProperty(window, name, { configurable: true, enumerable: false, writable: true, value: value }); };
            add('speechSynthesis', synth);
            add('SpeechSynthesis', SpeechSynthesis);
            if (!('SpeechSynthesisUtterance' in window)) add('SpeechSynthesisUtterance', SpeechSynthesisUtterance);
          } catch (e) {}
        })();
    """.trimIndent()
}
