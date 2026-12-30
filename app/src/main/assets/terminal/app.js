/*
 * Parroot terminal front-end.
 *
 * Bridges xterm.js (rendered in an Android WebView) and the Kotlin side:
 *   Kotlin -> JS : Parroot.write(base64 bytes), clear, reset, fit, focus,
 *                  setFontSize, setCursorBlink, cancelLongPress, clearSelection
 *   JS -> Kotlin : AndroidBridge.ready(cols, rows), input(string),
 *                  resize(cols, rows), onLongPress(x, y, text, rect),
 *                  onSelectionChanged(text, active, rect), animationsEnabled()
 *
 * Output is passed around as raw bytes (Uint8Array) so UTF-8 sequences split
 * across read() chunks are reassembled by xterm's own UTF-8 decoder.
 *
 * Text selection: long-pressing selects the word under the finger, or the
 * single cell (blank cells included) when there is no word there. Two handles
 * below the selection extend either endpoint across rows and blank cells.
 * While a selection exists the viewport stays pinned to the line where it
 * started so output does not scroll the text away; clearing the selection
 * resumes following the bottom. Android's floating ActionMode is opened
 * through AndroidBridge.onLongPress() and anchored to the selection rect.
 */
(function () {
  "use strict";

  var term = null;
  var fit = null;
  var started = false;

  var HANDLE_HEIGHT = 30;
  var HANDLE_PAD = 20; // distance from the text row to the knob centre

  var DEFAULT_PALETTE = {
    bg: "#282828", surface: "#32302f", surfaceAlt: "#3c3836", line: "#504945",
    textPrimary: "#fbf1c7", textBody: "#ebdbb2", textSecondary: "#bdae93",
    accent: "#fe8019", accentDim: "#4a2a17", danger: "#ff6250",
    warning: "#fabd2f", selectionBg: "#d5c4a1", selectionFg: "#282828",
    ansi: [
      "#282828", "#cc241d", "#98971a", "#d79921", "#458588", "#b16286",
      "#689d6a", "#a89984", "#928374", "#fb4934", "#b8bb26", "#fabd2f",
      "#83a598", "#d3869b", "#8ec07c", "#ebdbb2"
    ]
  };
  var currentPalette = DEFAULT_PALETTE;
  var currentFontFamily = "JetBrains Mono";
  var customFontFace = null;

  function normalizePalette(p) {
    if (!p) return currentPalette;
    if (typeof p === "string") {
      try { p = JSON.parse(p); } catch (e) { return currentPalette; }
    }
    var out = {};
    for (var k in DEFAULT_PALETTE) {
      if (Object.prototype.hasOwnProperty.call(DEFAULT_PALETTE, k)) {
        out[k] = (typeof p[k] === "string" && p[k]) ? p[k] : DEFAULT_PALETTE[k];
      }
    }
    out.ansi = (p.ansi && p.ansi.length === 16) ? p.ansi.slice() : DEFAULT_PALETTE.ansi.slice();
    return out;
  }

  function xtermTheme(p) {
    return {
      background: p.bg,
      foreground: p.textBody,
      cursor: p.accent,
      cursorAccent: p.bg,
      selectionBackground: p.selectionBg,
      selectionForeground: p.selectionFg,
      selectionInactiveBackground: p.line,
      black: p.ansi[0], red: p.ansi[1], green: p.ansi[2], yellow: p.ansi[3],
      blue: p.ansi[4], magenta: p.ansi[5], cyan: p.ansi[6], white: p.ansi[7],
      brightBlack: p.ansi[8], brightRed: p.ansi[9], brightGreen: p.ansi[10],
      brightYellow: p.ansi[11], brightBlue: p.ansi[12], brightPurple: p.ansi[13],
      brightCyan: p.ansi[14], brightWhite: p.ansi[15]
    };
  }

  function applyCssPalette(p) {
    var root = document.documentElement;
    if (!root) return;
    root.style.setProperty("--bg", p.bg);
    root.style.setProperty("--surface", p.surface);
    root.style.setProperty("--surface-alt", p.surfaceAlt);
    root.style.setProperty("--line", p.line);
    root.style.setProperty("--fg", p.textBody);
    root.style.setProperty("--fg-primary", p.textPrimary);
    root.style.setProperty("--fg-secondary", p.textSecondary);
    root.style.setProperty("--accent", p.accent);
    root.style.setProperty("--accent-dim", p.accentDim);
    root.style.setProperty("--danger", p.danger);
    root.style.setProperty("--warning", p.warning);
  }

  function applyPalette(p) {
    currentPalette = normalizePalette(p);
    applyCssPalette(currentPalette);
    if (term) term.options.theme = xtermTheme(currentPalette);
  }

  function fontStack(name) {
    return '"' + name + '", "JetBrains Mono", "Fira Code", "Roboto Mono", monospace';
  }

  function applyFontFamily(name) {
    currentFontFamily = name || "JetBrains Mono";
    if (term) {
      term.options.fontFamily = fontStack(currentFontFamily);
      fitNow();
    }
  }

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

  function centerTerminal() {
    var host = document.getElementById("term");
    var screen = document.querySelector(".xterm-screen");
    if (!host || !screen) return;
    var width = screen.getBoundingClientRect().width;
    if (width <= 0) return;
    var style = window.getComputedStyle(host);
    var padLeft = parseFloat(style.paddingLeft) || 0;
    var padRight = parseFloat(style.paddingRight) || 0;
    var contentWidth = host.clientWidth - padLeft - padRight;
    // Shift the grid by half the unused width so the left and right gutters
    // stay equal at any font size without changing FitAddon's available width.
    var half = Math.max(0, (contentWidth - width) / 2);
    screen.style.left = half + "px";
  }

  function fitNow() {
    if (!term || !fit) return;
    try {
      fit.fit();
      centerTerminal();
    } catch (e) {
      /* layout not ready yet */
    }
    if (selection) scheduleHandles();
  }

  // ---- touch text selection -------------------------------------------------

  var selection = null; // { start:{row,col}, end:{row,col}, pinLine:number }
  var selectionOverlay = null;
  var handleStart = null;
  var handleEnd = null;
  var dragSource = null; // handle element currently receiving touches
  var draggingHandle = null; // "start" | "end" | null
  var activeDrag = false; // finger still down after long-press
  var dragBase = null; // { start, end } word selected by long-press
  var edgeTimer = null;
  var edgePoint = null;
  var handlesFrame = 0;
  var cancelTouchTimer = function () {};

  function screenMetrics() {
    if (!term) return null;
    var screen = document.querySelector(".xterm-screen");
    if (!screen) return null;
    var rect = screen.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    return {
      rect: rect,
      cellW: rect.width / term.cols,
      cellH: rect.height / term.rows
    };
  }

  function cellFromPoint(clientX, clientY, biasY) {
    var m = screenMetrics();
    if (!m) return null;
    var buf = term.buffer.active;
    var col = Math.floor((clientX - m.rect.left) / m.cellW);
    var rowView = Math.floor((clientY + (biasY || 0) - m.rect.top) / m.cellH);
    col = Math.max(0, Math.min(term.cols - 1, col));
    rowView = Math.max(0, Math.min(term.rows - 1, rowView));
    var row = buf.viewportY + rowView;
    if (row < 0) row = 0;
    if (row >= buf.length) row = Math.max(0, buf.length - 1);
    return { col: col, row: row };
  }

  function cloneCell(cell) {
    return { col: cell.col, row: cell.row };
  }

  function compareCells(a, b) {
    if (a.row !== b.row) return a.row < b.row ? -1 : 1;
    if (a.col !== b.col) return a.col < b.col ? -1 : 1;
    return 0;
  }

  function isWordChar(ch) {
    return !!ch && !/[\s()\[\]{}'"`,;]/.test(ch);
  }

  function orderedSelection() {
    if (!selection) return null;
    if (compareCells(selection.start, selection.end) <= 0) {
      return { start: selection.start, end: selection.end };
    }
    return { start: selection.end, end: selection.start };
  }

  function repeatSpaces(count) {
    var s = "";
    for (var i = 0; i < count; i++) s += " ";
    return s;
  }

  // Reads the selected grid cells directly from the buffer so trailing blank
  // cells and completely empty lines can be selected like in a normal terminal.
  function selectionText() {
    var o = orderedSelection();
    if (!o || !term) return "";
    var buf = term.buffer.active;
    var parts = [];
    for (var row = o.start.row; row <= o.end.row; row++) {
      var line = buf.getLine(row);
      var c0 = (row === o.start.row) ? o.start.col : 0;
      var c1 = (row === o.end.row) ? o.end.col + 1 : term.cols;
      var lineLen = line ? line.length : 0;
      var from = Math.min(c0, lineLen);
      var to = Math.min(c1, lineLen);
      var piece = (line && to > from) ? line.translateToString(false, from, to) : "";
      if (lineLen < c1) {
        var padFrom = Math.max(c0, lineLen);
        if (c1 > padFrom) piece += repeatSpaces(c1 - padFrom);
      }
      if (row === o.start.row) {
        parts.push(piece);
      } else if (line && line.isWrapped && parts.length) {
        parts[parts.length - 1] += piece;
      } else {
        parts.push(piece);
      }
    }
    var text = parts.join("\n");
    if (/\S/.test(text)) {
      // Trim only the right edge of real text; an all-blank selection keeps
      // its spaces so copying empty cells still yields something.
      text = parts.map(function (part) {
        return part.replace(/ +$/, "");
      }).join("\n");
    }
    return text;
  }

  function applySelectionToTerm() {
    var o = orderedSelection();
    if (!o || !term) return;
    var cells = (o.end.row - o.start.row) * term.cols +
      (o.end.col - o.start.col) + 1;
    if (cells > 0) term.select(o.start.col, o.start.row, cells);
  }

  // Rect reported to Kotlin for positioning the floating ActionMode. It is
  // anchored to the first selected row so the bar stays inside the terminal
  // instead of dropping below the WebView over the extra keys.
  function selectionRect() {
    var o = orderedSelection();
    var m = screenMetrics();
    if (!o || !term || !m) return null;
    var buf = term.buffer.active;
    var rowView = o.start.row - buf.viewportY;
    if (rowView < 0 || rowView >= term.rows) return null;
    var left, right;
    if (o.end.row > o.start.row) {
      left = m.rect.left;
      right = m.rect.right;
    } else {
      left = m.rect.left + o.start.col * m.cellW;
      right = m.rect.left + (o.end.col + 1) * m.cellW;
    }
    var top = m.rect.top + rowView * m.cellH;
    var bottom = top + m.cellH;
    // Clear only the side where the anchor-row handle sits (the rounded
    // pointer is 30 CSS px tall), so the floating bar stays close to the
    // selected line instead of floating a full handle above and below.
    if (handleAboveForRow(rowView, m)) top -= HANDLE_HEIGHT;
    else bottom += HANDLE_HEIGHT;
    return { left: left, top: top, right: right, bottom: bottom };
  }

  function reportSelection(active) {
    var b = bridge();
    if (!b || !b.onSelectionChanged) return;
    var text = (active && selection) ? selectionText() : "";
    var rect = (active && selection) ? selectionRect() : null;
    if (rect) {
      b.onSelectionChanged(
        text, true,
        Math.round(rect.left), Math.round(rect.top),
        Math.round(rect.right), Math.round(rect.bottom)
      );
    } else {
      b.onSelectionChanged(text, !!active, 0, 0, 0, 0);
    }
  }

  function handleAboveForRow(rowView, m) {
    var host = document.getElementById("term");
    var containerBottom = host ? host.getBoundingClientRect().bottom : window.innerHeight;
    var yTop = m.rect.top + rowView * m.cellH;
    var yBottom = yTop + m.cellH;
    var spaceBelow = containerBottom - yBottom;
    var spaceAbove = yTop;
    if (spaceBelow >= HANDLE_HEIGHT) return false;
    if (spaceAbove >= HANDLE_HEIGHT) return true;
    return spaceAbove > spaceBelow;
  }

  function positionHandles() {
    if (!handleStart || !handleEnd) return;
    var m = screenMetrics();
    if (!selection || !m || !term) {
      handleStart.style.display = "none";
      handleEnd.style.display = "none";
      return;
    }
    var buf = term.buffer.active;
    // Each handle stays attached to its own endpoint even after the two
    // endpoints cross, so the knob under the finger never jumps away.
    var cmp = compareCells(selection.start, selection.end);
    var startAtRight = cmp > 0;
    var endAtRight = cmp >= 0;

    function place(el, cell, isRightEdge) {
      var rowView = cell.row - buf.viewportY;
      if (rowView < 0 || rowView >= term.rows) {
        el.style.display = "none";
        return;
      }
      var x = m.rect.left + (cell.col + (isRightEdge ? 1 : 0)) * m.cellW;
      var yTop = m.rect.top + rowView * m.cellH;
      var above = handleAboveForRow(rowView, m);
      var y = above ? yTop : yTop + m.cellH;
      el.style.display = "block";
      el.style.left = x + "px";
      el.style.top = y + "px";
      if (above) el.classList.add("above");
      else el.classList.remove("above");
      // A handle on the left edge of the block points right toward the text;
      // a handle on the right edge points left.
      el.classList.toggle("point-right", !isRightEdge);
      el.classList.toggle("point-left", isRightEdge);
    }

    place(handleStart, selection.start, startAtRight);
    place(handleEnd, selection.end, endAtRight);
  }

  function scheduleHandles() {
    if (handlesFrame) return;
    handlesFrame = window.requestAnimationFrame(function () {
      handlesFrame = 0;
      positionHandles();
    });
  }

  function ensureSelectionOverlay() {
    if (selectionOverlay) return;
    selectionOverlay = document.createElement("div");
    selectionOverlay.id = "selection-handles";
    handleStart = document.createElement("div");
    handleStart.className = "parroot-handle";
    handleStart.setAttribute("data-role", "start");
    handleEnd = document.createElement("div");
    handleEnd.className = "parroot-handle";
    handleEnd.setAttribute("data-role", "end");
    selectionOverlay.appendChild(handleStart);
    selectionOverlay.appendChild(handleEnd);
    document.body.appendChild(selectionOverlay);
    attachHandle(handleStart, "start");
    attachHandle(handleEnd, "end");
  }

  function stopEdgeTimer() {
    if (edgeTimer) {
      clearInterval(edgeTimer);
      edgeTimer = null;
    }
  }

  function doEdgeScroll() {
    if (!edgePoint || (!activeDrag && !draggingHandle) || !selection) {
      stopEdgeTimer();
      return;
    }
    var m = screenMetrics();
    if (!m) return;
    var scrolled = false;
    if (edgePoint.y < m.rect.top + m.cellH * 1.2) {
      term.scrollLines(-1);
      scrolled = true;
    } else if (edgePoint.y > m.rect.bottom - m.cellH * 1.2) {
      term.scrollLines(1);
      scrolled = true;
    }
    if (scrolled) {
      selection.pinLine = term.buffer.active.viewportY;
      applyDragPoint(edgePoint.x, edgePoint.y, edgePoint.bias || 0);
    }
  }

  function updateEdgeScroll(point) {
    edgePoint = point;
    var m = screenMetrics();
    if (!m) return;
    var nearEdge = point.y < m.rect.top + m.cellH * 1.2 ||
      point.y > m.rect.bottom - m.cellH * 1.2;
    if (nearEdge) {
      if (!edgeTimer) edgeTimer = setInterval(doEdgeScroll, 60);
    } else {
      stopEdgeTimer();
    }
  }

  function applyDragPoint(clientX, clientY, biasY) {
    if (!selection || !term) return;
    var pos = cellFromPoint(clientX, clientY, biasY);
    if (!pos) return;
    if (activeDrag && dragBase) {
      if (compareCells(pos, dragBase.start) < 0) {
        selection.start = cloneCell(pos);
        selection.end = cloneCell(dragBase.end);
      } else if (compareCells(pos, dragBase.end) > 0) {
        selection.start = cloneCell(dragBase.start);
        selection.end = cloneCell(pos);
      } else {
        selection.start = cloneCell(dragBase.start);
        selection.end = cloneCell(dragBase.end);
      }
    } else if (draggingHandle === "start") {
      selection.start = cloneCell(pos);
    } else if (draggingHandle === "end") {
      selection.end = cloneCell(pos);
    } else {
      return;
    }
    applySelectionToTerm();
    scheduleHandles();
    reportSelection(true);
  }

  function attachHandle(el, role) {
    el.addEventListener("touchstart", function (ev) {
      if (!selection) return;
      ev.preventDefault();
      ev.stopPropagation();
      dragSource = el;
      draggingHandle = role;
      activeDrag = false;
      dragBase = null;
      // The knob sits 20 CSS px outside the cell edge; subtract that offset
      // so grabbing the knob keeps the endpoint on the same row.
      var bias = el.classList.contains("above") ? HANDLE_PAD : -HANDLE_PAD;
      var t = ev.touches[0];
      edgePoint = { x: t.clientX, y: t.clientY, bias: bias };
    }, { passive: false });

    el.addEventListener("touchmove", function (ev) {
      if (dragSource !== el) return;
      ev.preventDefault();
      ev.stopPropagation();
      var t = ev.touches[0];
      var bias = el.classList.contains("above") ? HANDLE_PAD : -HANDLE_PAD;
      applyDragPoint(t.clientX, t.clientY, bias);
      updateEdgeScroll({ x: t.clientX, y: t.clientY, bias: bias });
    }, { passive: false });

    function endHandleDrag(ev) {
      if (dragSource !== el) return;
      ev.preventDefault();
      ev.stopPropagation();
      dragSource = null;
      draggingHandle = null;
      stopEdgeTimer();
      edgePoint = null;
    }

    el.addEventListener("touchend", endHandleDrag, { passive: false });
    el.addEventListener("touchcancel", endHandleDrag, { passive: false });
  }

  function beginSelectionAt(clientX, clientY) {
    var pos = cellFromPoint(clientX, clientY, 0);
    if (!pos || !term) return false;
    var line = term.buffer.active.getLine(pos.row);
    var text = line ? line.translateToString(true) : "";
    var start = cloneCell(pos);
    var end = cloneCell(pos);
    if (pos.col < text.length && isWordChar(text[pos.col])) {
      while (start.col > 0 && isWordChar(text[start.col - 1])) start.col--;
      while (end.col + 1 < text.length && isWordChar(text[end.col + 1])) end.col++;
    }
    // A press on a blank cell or separator selects that single cell; dragging
    // or the handles can then grow the range across empty cells and rows.
    selection = {
      start: start,
      end: end,
      pinLine: term.buffer.active.viewportY
    };
    ensureSelectionOverlay();
    applySelectionToTerm();
    scheduleHandles();
    return true;
  }

  function clearSelectionInternal(resumeScroll) {
    stopEdgeTimer();
    dragSource = null;
    draggingHandle = null;
    activeDrag = false;
    dragBase = null;
    edgePoint = null;
    selection = null;
    if (handleStart) handleStart.style.display = "none";
    if (handleEnd) handleEnd.style.display = "none";
    if (term && term.hasSelection && term.hasSelection()) {
      term.clearSelection();
    }
    if (resumeScroll && term) {
      term.scrollToBottom();
    }
  }

  function clearSelectionFromUserInput() {
    if (!selection && !(term && term.hasSelection && term.hasSelection())) return;
    clearSelectionInternal(true);
    reportSelection(false);
  }

  function restorePinnedViewport() {
    if (!term || !selection) return;
    var buf = term.buffer.active;
    var target = selection.pinLine;
    if (target > buf.baseY) target = buf.baseY;
    if (target < 0) target = 0;
    if (buf.viewportY !== target) term.scrollToLine(target);
    scheduleHandles();
  }

  // ---- inertial single-finger scrolling ------------------------------------
  //
  // xterm's stock touch handler moves scrollTop 1:1 and stops dead on lift.
  // We take over vertical drags after a small slop, scroll the viewport
  // directly, sample the recent finger speed and hand a decaying fling to
  // requestAnimationFrame so lifting the finger glides to a slow stop.

  var scrollViewport = null;
  var fling = null;
  var scrollNoteFrame = 0;
  var SCROLL_SLOP = 8;
  var FLING_DECAY = 0.95;
  var FLING_MIN = 0.02;
  var FLING_MAX = 4.5;

  function getViewport() {
    if (scrollViewport && scrollViewport.isConnected) return scrollViewport;
    scrollViewport = document.querySelector("#term .xterm-viewport");
    if (!scrollViewport && term && term._core && term._core.viewport) {
      scrollViewport = term._core.viewport._viewportElement || null;
    }
    return scrollViewport;
  }

  function stopFling() {
    if (fling) {
      if (fling.frame) window.cancelAnimationFrame(fling.frame);
      fling = null;
    }
  }

  function noteUserScrolled() {
    if (scrollNoteFrame) return;
    scrollNoteFrame = window.requestAnimationFrame(function () {
      scrollNoteFrame = 0;
      if (selection && term) {
        selection.pinLine = term.buffer.active.viewportY;
        scheduleHandles();
      }
    });
  }

  function scrollByPixels(delta) {
    var v = getViewport();
    if (!v || !delta) return false;
    var before = v.scrollTop;
    var max = Math.max(0, v.scrollHeight - v.clientHeight);
    var next = Math.max(0, Math.min(max, before + delta));
    if (Math.abs(next - before) < 0.01) return false;
    v.scrollTop = next;
    if (selection) noteUserScrolled();
    return true;
  }

  function startFling(velocity) {
    stopFling();
    if (!isFinite(velocity)) return;
    if (velocity > FLING_MAX) velocity = FLING_MAX;
    if (velocity < -FLING_MAX) velocity = -FLING_MAX;
    if (Math.abs(velocity) < 0.05) return;
    var state = {
      velocity: velocity,
      last: (window.performance && performance.now) ? performance.now() : Date.now(),
      frame: 0
    };
    fling = state;
    function step(now) {
      if (fling !== state) return;
      var dt = now - state.last;
      state.last = now;
      if (!(dt > 0)) dt = 16.67;
      if (dt > 32) dt = 32;
      var moved = scrollByPixels(state.velocity * dt);
      state.velocity *= Math.pow(FLING_DECAY, dt / 16.6667);
      if (!moved || Math.abs(state.velocity) < FLING_MIN) {
        fling = null;
        return;
      }
      state.frame = window.requestAnimationFrame(step);
    }
    state.frame = window.requestAnimationFrame(step);
  }

  function installTouchSelection(el) {
    var timer = null;
    var downX = 0;
    var downY = 0;
    var moved = false;
    var tapClears = false;
    var scrollTracking = false;
    var scrollDragging = false;
    var scrollLastY = 0;
    var scrollSamples = [];

    function resetScrollGesture() {
      scrollTracking = false;
      scrollDragging = false;
      scrollSamples = [];
    }

    function sampleScroll(y) {
      var now = (window.performance && performance.now) ? performance.now() : Date.now();
      scrollSamples.push({ y: y, t: now });
      while (scrollSamples.length > 2 && now - scrollSamples[0].t > 120) {
        scrollSamples.shift();
      }
    }

    function cancelTimer() {
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
    }

    cancelTouchTimer = function () {
      cancelTimer();
      activeDrag = false;
      dragBase = null;
      stopEdgeTimer();
      edgePoint = null;
    };

    // Capture phase: xterm's own touchmove scrolls the viewport, so while a
    // long-press drag is extending a selection this listener must intercept
    // the event before it reaches xterm.
    el.addEventListener("touchstart", function (ev) {
      stopFling();
      if (ev.target && ev.target.classList &&
          ev.target.classList.contains("parroot-handle")) {
        return;
      }
      cancelTimer();
      resetScrollGesture();
      if (ev.touches.length !== 1) {
        activeDrag = false;
        dragBase = null;
        stopEdgeTimer();
        tapClears = false;
        return;
      }
      var t = ev.touches[0];
      downX = t.clientX;
      downY = t.clientY;
      moved = false;
      tapClears = !!selection;
      scrollTracking = true;
      scrollLastY = downY;
      sampleScroll(downY);
      timer = setTimeout(function () {
        timer = null;
        if (moved) return;
        if (!beginSelectionAt(downX, downY)) return;
        scrollTracking = false;
        scrollDragging = false;
        tapClears = false;
        activeDrag = true;
        dragBase = {
          start: cloneCell(selection.start),
          end: cloneCell(selection.end)
        };
        edgePoint = { x: downX, y: downY, bias: 0 };
        var b = bridge();
        if (b && b.haptic) b.haptic();
        var text = selectionText();
        var rect = selectionRect();
        if (b && b.onLongPress) {
          b.onLongPress(
            Math.round(downX), Math.round(downY), text,
            rect ? Math.round(rect.left) : 0,
            rect ? Math.round(rect.top) : 0,
            rect ? Math.round(rect.right) : 0,
            rect ? Math.round(rect.bottom) : 0
          );
        }
        reportSelection(true);
      }, 420);
    }, { passive: false, capture: true });

    el.addEventListener("touchmove", function (ev) {
      if (dragSource) return;
      if (!ev.touches.length) return;
      if (ev.touches.length > 1) {
        cancelTimer();
        activeDrag = false;
        dragBase = null;
        tapClears = false;
        resetScrollGesture();
        stopEdgeTimer();
        return;
      }
      var t = ev.touches[0];
      if (activeDrag) {
        ev.preventDefault();
        ev.stopPropagation();
        applyDragPoint(t.clientX, t.clientY, 0);
        updateEdgeScroll({ x: t.clientX, y: t.clientY, bias: 0 });
        return;
      }
      if (scrollDragging) {
        ev.preventDefault();
        ev.stopPropagation();
        scrollByPixels(-(t.clientY - scrollLastY));
        scrollLastY = t.clientY;
        sampleScroll(t.clientY);
        return;
      }
      if (scrollTracking) {
        var dx = t.clientX - downX;
        var dy = t.clientY - downY;
        if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
          moved = true;
          tapClears = false;
          cancelTimer();
        }
        if (Math.abs(dy) > SCROLL_SLOP && Math.abs(dy) >= Math.abs(dx)) {
          cancelTimer();
          moved = true;
          tapClears = false;
          scrollDragging = true;
          ev.preventDefault();
          ev.stopPropagation();
          // Start the velocity window at the slop crossing so the initial
          // finger travel (which may have happened long before the move)
          // cannot inflate the fling speed.
          scrollSamples = [];
          sampleScroll(t.clientY);
          scrollByPixels(-(t.clientY - downY));
          scrollLastY = t.clientY;
        }
      }
    }, { passive: false, capture: true });

    el.addEventListener("touchend", function (ev) {
      if (dragSource) return;
      cancelTimer();
      if (scrollDragging) {
        ev.preventDefault();
        ev.stopPropagation();
        var now = (window.performance && performance.now) ? performance.now() : Date.now();
        var first = scrollSamples[0];
        var last = scrollSamples[scrollSamples.length - 1];
        if (first && last && last !== first && now - last.t < 80) {
          var dt = last.t - first.t;
          if (dt > 4) startFling(-(last.y - first.y) / dt);
        }
        resetScrollGesture();
        tapClears = false;
        return;
      }
      resetScrollGesture();
      if (activeDrag) {
        activeDrag = false;
        dragBase = null;
        stopEdgeTimer();
        edgePoint = null;
      } else if (tapClears && !moved) {
        // A plain tap outside the selection dismisses it and resumes follow.
        clearSelectionFromUserInput();
      }
      tapClears = false;
    }, { passive: false, capture: true });

    el.addEventListener("touchcancel", function (ev) {
      if (dragSource) return;
      cancelTimer();
      tapClears = false;
      resetScrollGesture();
      if (activeDrag) {
        activeDrag = false;
        dragBase = null;
        stopEdgeTimer();
        edgePoint = null;
      }
    }, { passive: false, capture: true });

    // Bubble phase: xterm has already applied manual scrolling; remember the
    // new viewport line so output stays frozen there while selection is open.
    el.addEventListener("touchmove", function () {
      if (selection && !activeDrag && !dragSource) {
        window.requestAnimationFrame(function () {
          if (selection && !activeDrag && !dragSource) {
            selection.pinLine = term.buffer.active.viewportY;
            scheduleHandles();
          }
        });
      }
    }, { passive: true });
  }

  // ---- Android IME composition ---------------------------------------------
  //
  // Android soft keyboards wrap every Latin word in an IME composition. Stock
  // xterm.js only forwards the committed word on compositionend and paints the
  // preedit in an opaque black .composition-view over the cursor. Forward the
  // live delta on every composition update instead; the shell echo and block
  // cursor stay visible while the preedit view stays transparent (xterm.css).

  function compositionDelta(sent, current) {
    var sentPoints = Array.from(sent);
    var currentPoints = Array.from(current);
    var shared = 0;
    while (shared < sentPoints.length &&
           shared < currentPoints.length &&
           sentPoints[shared] === currentPoints[shared]) {
      shared++;
    }
    var erase = "";
    for (var i = shared; i < sentPoints.length; i++) erase += "\u007f";
    return erase + currentPoints.slice(shared).join("");
  }

  function installAndroidComposition(t) {
    var helper = t._core && t._core._compositionHelper;
    if (!helper || !helper._textarea || !helper._compositionView) return;
    var sent = "";
    var base = "";
    var composing = false;

    function sendDelta(delta) {
      if (delta) helper._coreService.triggerDataEvent(delta, true);
    }

    function preeditFromTextarea() {
      var value = helper._textarea.value || "";
      if (base && value.lastIndexOf(base, 0) === 0) {
        return value.substring(base.length);
      }
      return value;
    }

    function syncFromTextarea() {
      if (!composing) return;
      var current = preeditFromTextarea();
      if (current === sent) return;
      var delta = compositionDelta(sent, current);
      sent = current;
      sendDelta(delta);
    }

    function finishComposition(current) {
      if (!composing) return;
      if (typeof current !== "string") {
        current = preeditFromTextarea();
        if (!current) current = helper._compositionView.textContent || "";
      }
      var delta = compositionDelta(sent, current);
      composing = false;
      sent = "";
      base = "";
      helper._isComposing = false;
      helper._isSendingComposition = false;
      helper._compositionView.classList.remove("active");
      helper._compositionView.textContent = "";
      helper._textarea.value = "";
      sendDelta(delta);
    }

    helper.compositionstart = function () {
      composing = true;
      sent = "";
      base = helper._textarea.value || "";
      helper._isComposing = true;
      helper._isSendingComposition = false;
      helper._compositionView.textContent = "";
      helper._compositionView.classList.add("active");
    };

    helper.compositionupdate = function (ev) {
      if (!composing) return;
      var data = (ev && typeof ev.data === "string") ? ev.data : helper._textarea.value;
      helper._compositionView.textContent = data;
      helper.updateCompositionElements();
      // The input event usually syncs first; this timer catches IMEs that
      // update the textarea without a separate input event.
      setTimeout(syncFromTextarea, 0);
    };

    helper.compositionend = function () {
      finishComposition();
    };

    helper.keydown = function (ev) {
      if (composing) {
        if (ev.keyCode === 229) return false;
        if (ev.keyCode === 16 || ev.keyCode === 17 || ev.keyCode === 18) return false;
        finishComposition();
      }
      if (ev.keyCode !== 229) return true;
      if (typeof helper._handleAnyTextareaChanges === "function") {
        helper._handleAnyTextareaChanges();
      }
      return false;
    };

    helper._textarea.addEventListener("input", function () {
      if (composing) syncFromTextarea();
    }, false);

    // Capture the final committed text from event.data before xterm's own
    // bubble listener runs the (now no-op) helper.compositionend().
    helper._textarea.addEventListener("compositionend", function (ev) {
      if (!composing) return;
      var current = preeditFromTextarea();
      if (!current && ev && typeof ev.data === "string") current = ev.data;
      finishComposition(current);
    }, true);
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
      if (opts.palette) applyPalette(opts.palette);
      if (opts.fontFamily && !opts.customFont) {
        currentFontFamily = opts.fontFamily;
      }
      if (term) {
        if (opts.fontSize) {
          term.options.fontSize = opts.fontSize;
          fitNow();
        }
        term.options.cursorBlink = animationsEnabled();
        applyPalette(currentPalette);
        term.options.fontFamily = fontStack(currentFontFamily);
        fitNow();
        return;
      }

      applyCssPalette(currentPalette);
      term = new Terminal({
        fontFamily: fontStack(currentFontFamily),
        fontSize: opts.fontSize || 13,
        lineHeight: 1.12,
        letterSpacing: 0,
        cursorBlink: animationsEnabled(),
        cursorStyle: "block",
        cursorInactiveStyle: "block",
        scrollback: 5000,
        allowTransparency: false,
        convertEol: false,
        windowsMode: false,
        theme: xtermTheme(currentPalette)
      });

      fit = new FitAddon.FitAddon();
      term.loadAddon(fit);
      term.open(document.getElementById("term"));
      // The viewport hides its scrollbar through CSS, so xterm's measured
      // width is 0 and it falls back to a 15 px right gutter that FitAddon
      // then subtracts from the terminal width. Force it to 0 so text and
      // padding stay symmetric on both edges.
      if (term._core && term._core.viewport) {
        term._core.viewport.scrollBarWidth = 0;
      }
      installAndroidComposition(term);

      term.onData(function (data) {
        if (data) clearSelectionFromUserInput();
        var b = bridge();
        if (b) b.input(data);
      });

      term.onResize(function (size) {
        scheduleHandles();
        var b = bridge();
        if (started && b) b.resize(size.cols, size.rows);
      });

      term.onScroll(function () {
        if (selection) scheduleHandles();
      });

      // Output keeps arriving while text is selected. Restore the pinned
      // viewport after each parsed write so the selection stays in place
      // instead of following the bottom.
      term.onWriteParsed(function () {
        if (selection) restorePinnedViewport();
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
        clearSelectionFromUserInput();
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
        clearSelectionInternal(false);
        term.write("\u001bc");
        term.scrollToBottom();
      }
    },

    reset: function () {
      if (term) {
        clearSelectionInternal(false);
        term.reset();
        term.scrollToBottom();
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

    setPalette: function (palette) {
      applyPalette(palette);
    },

    setFontFamily: function (name) {
      if (customFontFace && document.fonts && document.fonts.delete) {
        try { document.fonts.delete(customFontFace); } catch (e) { /* ignore */ }
        customFontFace = null;
      }
      applyFontFamily(name || "JetBrains Mono");
    },

    setCustomFont: function (b64) {
      if (!b64) {
        applyFontFamily("JetBrains Mono");
        return;
      }
      var family = "ParrootCustom";
      var src = "url(data:font/ttf;base64," + b64 + ")";
      if (typeof FontFace !== "undefined" && document.fonts && document.fonts.add) {
        var face;
        try {
          face = new FontFace(family, src);
        } catch (e) {
          applyFontFamily("JetBrains Mono");
          return;
        }
        face.load().then(function (loaded) {
          try {
            var stale = [];
            document.fonts.forEach(function (f) {
              if (f.family === family || f.family === '"' + family + '"') stale.push(f);
            });
            for (var i = 0; i < stale.length; i++) {
              try { document.fonts.delete(stale[i]); } catch (e) { /* ignore */ }
            }
          } catch (e) { /* ignore */ }
          try { document.fonts.add(loaded); } catch (e) { /* ignore */ }
          customFontFace = loaded;
          applyFontFamily(family);
        }).catch(function () {
          applyFontFamily("JetBrains Mono");
        });
        return;
      }
      var style = document.getElementById("parroot-custom-font");
      if (!style) {
        style = document.createElement("style");
        style.id = "parroot-custom-font";
        document.head.appendChild(style);
      }
      style.textContent = "@font-face{font-family:\"" + family +
        "\";src:" + src + " format(\"truetype\");}";
      applyFontFamily(family);
    },

    cancelLongPress: function () {
      cancelTouchTimer();
    },

    clearSelection: function () {
      clearSelectionInternal(true);
    },

    fit: fitNow,

    focus: function () {
      if (term) term.focus();
    }
  };
})();
