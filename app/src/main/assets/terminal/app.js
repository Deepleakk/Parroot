/*
 * Parroot terminal front-end.
 *
 * Bridges xterm.js (rendered in an Android WebView) and the Kotlin side:
 *   Kotlin -> JS : Parroot.write(base64 bytes), clear, reset, fit, focus,
 *                  setFontSize
 *   JS -> Kotlin : AndroidBridge.ready(cols, rows), input(string),
 *                  resize(cols, rows), copy(string)
 *
 * Output is passed around as raw bytes (Uint8Array) so UTF-8 sequences split
 * across read() chunks are reassembled by xterm's own UTF-8 decoder.
 *
 * Text selection: long-pressing a word selects it (and can be dragged along
 * the line to extend); releasing copies the selection to the Android
 * clipboard via AndroidBridge.copy(). The options sheet lives behind the
 * toolbar's overflow button, never on a long-press.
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

  // ---- touch text selection -------------------------------------------------

  function cellFromPoint(clientX, clientY) {
    var screen = document.querySelector(".xterm-screen");
    if (!screen || !term) return null;
    var rect = screen.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    var col = Math.floor((clientX - rect.left) / rect.width * term.cols);
    var rowView = Math.floor((clientY - rect.top) / rect.height * term.rows);
    col = Math.max(0, Math.min(term.cols - 1, col));
    rowView = Math.max(0, Math.min(term.rows - 1, rowView));
    var buf = term.buffer.active;
    var row = buf.viewportY + rowView;
    if (row < 0 || row >= buf.length) return null;
    var line = buf.getLine(row);
    if (!line) return null;
    return { col: col, row: row, text: line.translateToString(true) };
  }

  function isWordChar(ch) {
    return !!ch && !/[\s()\[\]{}'"`,;]/.test(ch);
  }

  // Returns true when a word was found and selected.
  function beginWordSelection(clientX, clientY) {
    var pos = cellFromPoint(clientX, clientY);
    if (!pos || !pos.text.length) return null;
    var col = Math.min(pos.col, pos.text.length - 1);
    if (!isWordChar(pos.text[col])) {
      return null;
    }
    var start = col;
    var end = col;
    while (start > 0 && isWordChar(pos.text[start - 1])) start--;
    while (end + 1 < pos.text.length && isWordChar(pos.text[end + 1])) end++;
    term.select(start, pos.row, end - start + 1);
    return {
      row: pos.row,
      lineLen: pos.text.length,
      anchorStart: start,
      anchorEnd: end
    };
  }

  function installTouchSelection(el) {
    var timer = null;
    var downX = 0;
    var downY = 0;
    var moved = false;
    var selecting = null; // { row, lineLen, anchorStart, anchorEnd }

    function cancelTimer() {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
    }

    function copySelection() {
      var text = term ? term.getSelection() : "";
      if (text) {
        var b = bridge();
        if (b) b.copy(text);
      }
    }

    el.addEventListener("touchstart", function (ev) {
      cancelTimer();
      selecting = null;
      if (ev.touches.length !== 1) return;
      var t = ev.touches[0];
      downX = t.clientX;
      downY = t.clientY;
      moved = false;
      timer = setTimeout(function () {
        timer = null;
        if (moved) return;
        selecting = beginWordSelection(downX, downY);
        if (selecting) {
          // Clear any leftover selection state when the word isn't found.
          var b = bridge();
          if (b && b.haptic) b.haptic();
        }
      }, 420);
    }, { passive: true });

    el.addEventListener("touchmove", function (ev) {
      if (!ev.touches.length) return;
      var t = ev.touches[0];
      if (selecting) {
        ev.preventDefault();
        var pos = cellFromPoint(t.clientX, t.clientY);
        if (!pos) return;
        var col = Math.min(pos.col, selecting.lineLen - 1);
        var start = Math.min(selecting.anchorStart, col);
        var end = Math.max(selecting.anchorEnd, col);
        if (end >= selecting.lineLen) end = selecting.lineLen - 1;
        term.select(start, selecting.row, end - start + 1);
        return;
      }
      if (Math.abs(t.clientX - downX) > 10 || Math.abs(t.clientY - downY) > 10) {
        moved = true;
        cancelTimer();
      }
    }, { passive: false });

    el.addEventListener("touchend", function () {
      cancelTimer();
      if (selecting) {
        copySelection();
        selecting = null;
      }
    }, { passive: true });

    el.addEventListener("touchcancel", function () {
      cancelTimer();
      selecting = null;
    }, { passive: true });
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
          selectionBackground: "rgba(0, 230, 118, 0.35)",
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

      if (window.visualViewport) {
        window.visualViewport.addEventListener("resize", function () {
          fitNow();
        });
      }

      // Long-press selection on the terminal area.
      installTouchSelection(document.getElementById("term"));
      document.addEventListener("contextmenu", function (ev) {
        ev.preventDefault();
      });

      // Typing on the soft keyboard clears any selection, like a real terminal.
      term.onKey(function () {
        if (term.hasSelection && term.hasSelection()) {
          term.clearSelection();
        }
      });

      fitNow();

      var notify = function () {
        fitNow();
        started = true;
        var b = bridge();
        if (b) b.ready(term.cols, term.rows);
      };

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
