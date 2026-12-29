/*
 * Parroot terminal front-end.
 *
 * Bridges xterm.js (rendered in an Android WebView) and the Kotlin side:
 *   Kotlin -> JS : Parroot.write(base64 bytes), clear, reset, fit, focus,
 *                  setFontSize
 *   JS -> Kotlin : AndroidBridge.ready(cols, rows), input(string),
 *                  resize(cols, rows)
 *
 * Output is passed around as raw bytes (Uint8Array) so UTF-8 sequences split
 * across read() chunks are reassembled by xterm's own UTF-8 decoder.
 */
(function () {
  "use strict";

  var term = null;
  var fit = null;
  var started = false;
  var bridge = function () {
    return (typeof AndroidBridge !== "undefined") ? AndroidBridge : null;
  };

  function bytesFromBase64(b64) {
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  }

  function fitNow() {
    if (!term || !fit) return;
    try {
      fit.fit();
    } catch (e) {
      /* layout not ready yet */
    }
  }

  window.Parroot = {
    init: function (opts) {
      opts = opts || {};
      if (term) {
        if (opts.fontSize) {
          term.options.fontSize = opts.fontSize;
          fitNow();
        }
        return;
      }

      term = new Terminal({
        fontFamily: '"JetBrains Mono", "Fira Code", "Roboto Mono", monospace',
        fontSize: opts.fontSize || 13,
        lineHeight: 1.12,
        letterSpacing: 0,
        cursorBlink: true,
        cursorStyle: "bar",
        cursorWidth: 2,
        scrollback: 5000,
        allowTransparency: false,
        convertEol: false,
        windowsMode: false,
        theme: {
          background: "#0b0f14",
          foreground: "#d7e3ee",
          cursor: "#00e676",
          cursorAccent: "#0b0f14",
          selectionBackground: "rgba(0, 230, 118, 0.28)",
          black: "#1b222c",
          red: "#ff5f6d",
          green: "#4cff8b",
          yellow: "#ffd166",
          blue: "#5ab0ff",
          magenta: "#c792ea",
          cyan: "#4dd0e1",
          white: "#d7e3ee",
          brightBlack: "#5c6b7a",
          brightRed: "#ff7b86",
          brightGreen: "#7dffab",
          brightYellow: "#ffe08a",
          brightBlue: "#84c5ff",
          brightMagenta: "#dbb0ff",
          brightCyan: "#7fe3ef",
          brightWhite: "#ffffff"
        }
      });

      fit = new FitAddon.FitAddon();
      term.loadAddon(fit);
      term.open(document.getElementById("term"));

      term.onData(function (data) {
        var b = bridge();
        if (b) b.input(data);
      });

      term.onResize(function (size) {
        var b = bridge();
        if (started && b) b.resize(size.cols, size.rows);
      });

      window.addEventListener("resize", function () {
        fitNow();
      });

      // Visual viewport moves when the soft keyboard opens/closes; refit
      // shortly after so the PTY size follows the keyboard.
      if (window.visualViewport) {
        window.visualViewport.addEventListener("resize", function () {
          fitNow();
        });
      }

      fitNow();

      var notify = function () {
        fitNow();
        started = true;
        var b = bridge();
        if (b) b.ready(term.cols, term.rows);
      };

      // Wait for the bundled font so fit() measures the real cell size.
      var fontsReady = (document.fonts && document.fonts.ready)
        ? document.fonts.ready
        : Promise.resolve();
      fontsReady.then(function () {
        setTimeout(notify, 60);
      }).catch(function () {
        setTimeout(notify, 60);
      });
    },

    write: function (b64) {
      if (term) term.write(bytesFromBase64(b64));
    },

    clear: function () {
      if (term) {
        term.write("\u001bc");
      }
    },

    reset: function () {
      if (term) {
        term.reset();
        fitNow();
      }
    },

    setFontSize: function (px) {
      if (term && px) {
        term.options.fontSize = px;
        fitNow();
      }
    },

    fit: fitNow,

    focus: function () {
      if (term) term.focus();
    }
  };
})();
