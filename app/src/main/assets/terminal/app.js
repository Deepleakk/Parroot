/*
 * Parroot terminal front-end.
 *
 * Bridges xterm.js (rendered in an Android WebView) and the Kotlin side:
 *   Kotlin -> JS : Parroot.write(base64 bytes), clear, reset, fit, focus,
 *                  setFontSize, setCursorBlink, cancelLongPress, clearSelection
 *   JS -> Kotlin : AndroidBridge.ready(cols, rows), input(string),
 *                  resize(cols, rows), onLongPress(x, y, text),
 *                  onSelectionChanged(text), animationsEnabled()
 *
 * Output is passed around as raw bytes (Uint8Array) so UTF-8 sequences split
 * across read() chunks are reassembled by xterm's own UTF-8 decoder.
 *
 * Text selection: long-pressing selects the word (or the trimmed line when
 * the press lands on a separator) and opens the native context bar through
 * AndroidBridge.onLongPress(); dragging extends the selection. Copy, paste,
 * session and more... live in that native bar, not in the WebView.
 */
(function () {
  "use strict";

  var term = null;
  var fit = null;
  var started = false;
  var cancelTouchTimer = function () {};

  function bridge() {
    return (typeof AndroidBridge !== "undefined") ? AndroidBridge : null;
  }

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

  // Selects the word under the press. If the press lands on whitespace or a
  // separator, the whole trimmed line is selected so Copy still has a target.
  function beginWordSelection(clientX, clientY) {
    var pos = cellFromPoint(clientX, clientY);
    if (!pos || !pos.text.length) return null;
    var text = pos.text;
    var col = Math.min(pos.col, text.length - 1);
    var start = col;
    var end = col;
    if (isWordChar(text[col])) {
      while (start > 0 && isWordChar(text[start - 1])) start--;
      while (end + 1 < text.length && isWordChar(text[end + 1])) end++;
    } else {
      start = 0;
      end = text.length - 1;
      while (start < text.length && /\s/.test(text[start])) start++;
      while (end >= 0 && /\s/.test(text[end])) end--;
      if (start > end) return null;
    }
    term.select(start, pos.row, end - start + 1);
    return {
      row: pos.row,
      lineLen: text.length,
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

    function reportSelection() {
      var b = bridge();
      if (b && b.onSelectionChanged) {
        b.onSelectionChanged(term ? term.getSelection() : "");
      }
    }

    function setSelection(selectingInfo, pos) {
      if (!term || !selectingInfo || !pos) return;
      var anchorRow = selectingInfo.row;
      var anchorStart = selectingInfo.anchorStart;
      var anchorEnd = selectingInfo.anchorEnd;
      var row = pos.row;
      var col = pos.col;
      var startRow, startCol, endRow, endCol;
      if (row < anchorRow || (row === anchorRow && col < anchorStart)) {
        startRow = row;
        startCol = col;
        endRow = anchorRow;
        endCol = anchorEnd;
      } else if (row > anchorRow || (row === anchorRow && col > anchorEnd)) {
        startRow = anchorRow;
        startCol = anchorStart;
        endRow = row;
        endCol = col;
      } else {
        startRow = anchorRow;
        startCol = anchorStart;
        endRow = anchorRow;
        endCol = anchorEnd;
      }
      var cells = (endRow - startRow) * term.cols + (endCol - startCol) + 1;
      if (cells > 0) {
        term.select(startCol, startRow, cells);
        reportSelection();
      }
    }

    cancelTouchTimer = function () {
      cancelTimer();
      selecting = null;
    };

    el.addEventListener("touchstart", function (ev) {
      cancelTimer();
      selecting = null;
      if (ev.touches.length !== 1) {
        cancelTouchTimer();
        return;
      }
      var t = ev.touches[0];
      downX = t.clientX;
      downY = t.clientY;
      moved = false;
      timer = setTimeout(function () {
        timer = null;
        if (moved) return;
        selecting = beginWordSelection(downX, downY);
        var b = bridge();
        if (b && b.haptic) b.haptic();
        var selected = term ? term.getSelection() : "";
        if (b && b.onLongPress) {
          b.onLongPress(Math.round(downX), Math.round(downY), selected);
        }
        if (b && b.onSelectionChanged) b.onSelectionChanged(selected);
      }, 420);
    }, { passive: true });

    el.addEventListener("touchmove", function (ev) {
      if (!ev.touches.length) return;
      if (ev.touches.length > 1) {
        cancelTouchTimer();
        return;
      }
      var t = ev.touches[0];
      if (selecting) {
        ev.preventDefault();
        var pos = cellFromPoint(t.clientX, t.clientY);
        if (pos) setSelection(selecting, pos);
        return;
      }
      if (Math.abs(t.clientX - downX) > 10 || Math.abs(t.clientY - downY) > 10) {
        moved = true;
        cancelTimer();
      }
    }, { passive: false });

    el.addEventListener("touchend", function () {
      cancelTimer();
      // Keep the selection and the native bar open; copying is explicit.
      selecting = null;
    }, { passive: true });

    el.addEventListener("touchcancel", function () {
      cancelTimer();
      selecting = null;
    }, { passive: true });
  }

  function animationsEnabled() {
    var b = bridge();
    if (b && b.animationsEnabled) {
      try {
        return !!b.animationsEnabled();
      } catch (e) {
        /* fall through */
      }
    }
    if (window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      return false;
    }
    return true;
  }

  window.Parroot = {
    init: function (opts) {
      opts = opts || {};
      if (term) {
        if (opts.fontSize) {
          term.options.fontSize = opts.fontSize;
          fitNow();
        }
        term.options.cursorBlink = animationsEnabled();
        return;
      }

      term = new Terminal({
        fontFamily: '"JetBrains Mono", "Fira Code", "Roboto Mono", monospace',
        fontSize: opts.fontSize || 13,
        lineHeight: 1.12,
        letterSpacing: 0,
        cursorBlink: animationsEnabled(),
        cursorStyle: "block",
        scrollback: 5000,
        allowTransparency: false,
        convertEol: false,
        windowsMode: false,
        theme: {
          background: "#282828",
          foreground: "#ebdbb2",
          cursor: "#fe8019",
          cursorAccent: "#282828",
          selectionBackground: "rgba(254, 128, 25, 0.28)",
          black: "#282828",
          red: "#cc241d",
          green: "#98971a",
          yellow: "#d79921",
          blue: "#458588",
          magenta: "#b16286",
          cyan: "#689d6a",
          white: "#a89984",
          brightBlack: "#928374",
          brightRed: "#fb4934",
          brightGreen: "#b8bb26",
          brightYellow: "#fabd2f",
          brightBlue: "#83a598",
          brightPurple: "#d3869b",
          brightCyan: "#8ec07c",
          brightWhite: "#ebdbb2"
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
      document.addEventListener("gesturestart", function (ev) {
        ev.preventDefault();
      }, { passive: false });

      // Typing on the soft keyboard clears any selection, like a real terminal.
      term.onKey(function () {
        if (term.hasSelection && term.hasSelection()) {
          term.clearSelection();
          var b = bridge();
          if (b && b.onSelectionChanged) b.onSelectionChanged("");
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

    setCursorBlink: function (enabled) {
      if (term) term.options.cursorBlink = !!enabled;
    },

    cancelLongPress: function () {
      cancelTouchTimer();
    },

    clearSelection: function () {
      if (term && term.hasSelection && term.hasSelection()) {
        term.clearSelection();
      }
    },

    fit: fitNow,

    focus: function () {
      if (term) term.focus();
    }
  };
})();
