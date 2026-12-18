// Дамп иерархии view в процессе лаунчера: классы, размеры, положение, прозрачность.
// Ничего не меняет в системе, только читает и печатает через console.log.
import Java from "frida-java-bridge";

const MAX_LINES = 5000;
let printed = 0;

function out(s) {
  if (printed++ < MAX_LINES) console.log(s);
}

function safe(fn, fallback) {
  try {
    return fn();
  } catch (e) {
    return fallback;
  }
}

Java.perform(() => {
  const Activity = Java.use("android.app.Activity");
  const View = Java.use("android.view.View");
  const ViewGroup = Java.use("android.view.ViewGroup");
  const TextView = Java.use("android.widget.TextView");
  const found = [];

  out("=== DUMP START ===");
  out("pid process: " + Process.id);

  Java.choose("android.app.Activity", {
    onMatch(inst) {
      found.push(Java.retain(inst));
    },
    onComplete() {
      out("activities found: " + found.length);
      Java.scheduleOnMainThread(() => {
        try {
          for (const act of found) {
            const a = Java.cast(act, Activity);
            out("");
            out("### ACTIVITY " + a.getClass().getName() + " resumed=" + safe(() => a.hasWindowFocus(), "?"));
            const decor = a.getWindow().getDecorView();
            walk(decor, 0);
          }
        } catch (e) {
          out("ERR " + e + (e.stack ? "\n" + e.stack : ""));
        }
        out("=== DONE ===");
      });
    },
  });

  function walk(v, depth) {
    if (printed >= MAX_LINES) return;
    const view = Java.cast(v, View);
    const loc = Java.array("int", [0, 0]);
    view.getLocationOnScreen(loc);
    const id = view.getId();
    let idName = "";
    if (id > 0) {
      idName = safe(() => view.getResources().getResourceEntryName(id), "");
    }
    const desc = safe(() => {
      const d = view.getContentDescription();
      return d === null ? "" : String(d.toString()).slice(0, 24);
    }, "");
    let text = "";
    if (TextView.class.isInstance(view)) {
      text = safe(() => String(Java.cast(view, TextView).getText().toString()).slice(0, 24), "");
    }
    out(
      " ".repeat(Math.min(depth, 40)) +
        view.getClass().getName() +
        " [" + loc[0] + "," + loc[1] + " " + view.getWidth() + "x" + view.getHeight() + "]" +
        " vis=" + view.getVisibility() +
        " a=" + view.getAlpha().toFixed(2) +
        " tr=" + view.getTranslationX().toFixed(0) + "," + view.getTranslationY().toFixed(0) +
        (view.isClickable() ? " click" : "") +
        (idName ? " id=" + idName : "") +
        (desc ? " desc=\"" + desc + "\"" : "") +
        (text ? " text=\"" + text + "\"" : "")
    );
    if (ViewGroup.class.isInstance(view)) {
      const g = Java.cast(view, ViewGroup);
      const n = g.getChildCount();
      for (let i = 0; i < n; i++) walk(g.getChildAt(i), depth + 1);
    }
  }
});
