#!/usr/bin/env python3
"""Compiles and draws the cluster map's GLSL ES shaders with a real driver compiler.

Nothing in the Gradle build compiles GLSL: only the car's graphics driver does, at run time, and a
shader it refuses draws nothing and raises nothing. From 2.2.8-beta19 to beta22 a variable named
"half" (a reserved word) took the cluster map's rounded corners and edge fade away that way (#86).

This runs the shaders of ClusterShaders (ClusterBlit.kt) in WebGL 1, which is GLSL ES 1.00 like the
car, in headless Chrome or Chromium with SwiftShader (no GPU needed):
- every program must compile and link (WebGL has no external textures: the picture's fragment
  shader is checked with a 2D sampler in their place);
- the corner pass must draw what its signed-distance formula says, with and without the fade;
- the label pass must draw its texture;
- a shader with the reserved word must be refused, which proves the compiler is a strict one.

Usage: python3 scripts/check_shaders.py   (CHROME=/path/to/chrome to choose the browser)
Exit code 0 when everything holds, 1 otherwise.
"""
import html
import json
import math
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOURCE = os.path.join(ROOT, "app/src/main/java/com/andrerinas/openheadunit/aap/ClusterBlit.kt")
TOLERANCE = 2  # of 255, for the GPU's rounding


def shaders():
    text = open(SOURCE, encoding="utf-8").read()
    start = text.index("internal object ClusterShaders")
    found = {name: body.strip() for name, body in re.findall(r'const val (\w+) = """(.*?)"""', text[start:], re.S)}
    for name in ("VERTEX", "FRAGMENT", "CORNER_VERTEX", "CORNER_FRAGMENT", "LABEL_VERTEX", "LABEL_FRAGMENT"):
        if name not in found:
            sys.exit(f"{name} not found in ClusterShaders ({SOURCE})")
    return found


def browser():
    if os.environ.get("CHROME"):
        return os.environ["CHROME"]
    for name in ("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "chrome"):
        path = shutil.which(name)
        if path:
            return path
    for path in ("C:/Program Files/Google/Chrome/Application/chrome.exe",
                 "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe",
                 "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"):
        if os.path.exists(path):
            return path
    sys.exit("no Chrome or Chromium found: set CHROME to its path")


PAGE = """<!doctype html><meta charset="utf-8"><pre id="out">pending</pre><script>
const PROGRAMS = %s, DRAWS = %s;
const out = {programs: {}, draws: {}};
try {
  const canvas = document.createElement('canvas');
  const gl = canvas.getContext('webgl', {antialias: false, preserveDrawingBuffer: true, premultipliedAlpha: false});
  if (!gl) throw new Error('no WebGL');
  out.renderer = gl.getParameter(gl.RENDERER) + ' / ' + gl.getParameter(gl.SHADING_LANGUAGE_VERSION);
  const linked = {};
  function shader(type, src) {
    const s = gl.createShader(type); gl.shaderSource(s, src); gl.compileShader(s);
    return {id: s, ok: !!gl.getShaderParameter(s, gl.COMPILE_STATUS), log: (gl.getShaderInfoLog(s) || '').trim()};
  }
  for (const [name, [v, f]] of Object.entries(PROGRAMS)) {
    const vs = shader(gl.VERTEX_SHADER, v), fs = shader(gl.FRAGMENT_SHADER, f);
    const r = {ok: vs.ok && fs.ok, log: [vs.log, fs.log].filter(x => x).join(' | ')};
    if (r.ok) {
      const p = gl.createProgram(); gl.attachShader(p, vs.id); gl.attachShader(p, fs.id); gl.linkProgram(p);
      r.ok = !!gl.getProgramParameter(p, gl.LINK_STATUS);
      if (!r.ok) r.log = (gl.getProgramInfoLog(p) || 'link failed').trim();
      else linked[name] = p;
    }
    out.programs[name] = r;
  }
  const quad = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, quad);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
  function attribute(p, name) {
    const a = gl.getAttribLocation(p, name);
    if (a >= 0) { gl.enableVertexAttribArray(a); gl.vertexAttribPointer(a, 2, gl.FLOAT, false, 0, 0); }
  }
  for (const d of DRAWS) {
    const p = linked[d.program];
    if (!p) { out.draws[d.name] = null; continue; }
    canvas.width = d.w; canvas.height = d.h;
    gl.viewport(0, 0, d.w, d.h); gl.clearColor(0, 0, 0, 1); gl.clear(gl.COLOR_BUFFER_BIT);
    if (d.kind === 'corner') {
      // As ClusterBlit: the picture (white here), then black painted back with the pass's alpha.
      gl.enable(gl.SCISSOR_TEST); gl.scissor(d.rect[0], d.rect[1], d.rect[2], d.rect[3]);
      gl.clearColor(1, 1, 1, 1); gl.clear(gl.COLOR_BUFFER_BIT); gl.disable(gl.SCISSOR_TEST);
      gl.viewport(d.rect[0], d.rect[1], d.rect[2], d.rect[3]);
      gl.enable(gl.BLEND); gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
      gl.useProgram(p);
      gl.uniform4f(gl.getUniformLocation(p, 'uRect'), d.rect[0], d.rect[1], d.rect[2], d.rect[3]);
      gl.uniform1f(gl.getUniformLocation(p, 'uRadius'), d.radius);
      gl.uniform1f(gl.getUniformLocation(p, 'uFade'), d.fade);
      attribute(p, 'aPosition');
    } else {
      // The label pass: a texture of one colour must come out as that colour.
      const t = gl.createTexture(); gl.bindTexture(gl.TEXTURE_2D, t);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array(d.colour));
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
      gl.useProgram(p);
      attribute(p, 'aPosition'); attribute(p, 'aTexCoord');
    }
    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    gl.disable(gl.BLEND);
    const px = new Uint8Array(d.w * d.h * 4);
    gl.readPixels(0, 0, d.w, d.h, gl.RGBA, gl.UNSIGNED_BYTE, px);
    let hex = '';
    for (let i = 0; i < px.length; i += 4) hex += (px[i] < 16 ? '0' : '') + px[i].toString(16) + (px[i+1] < 16 ? '0' : '') + px[i+1].toString(16);
    out.draws[d.name] = {error: gl.getError(), pixels: hex};
  }
} catch (e) { out.error = String(e); }
document.getElementById('out').textContent = JSON.stringify(out);
</script>"""


def expected_alpha(d, x, y):
    left, bottom, w, h = d["rect"]
    r = d["radius"]
    qx = abs(x + 0.5 - left - w / 2) - (w / 2 - r)
    qy = abs(y + 0.5 - bottom - h / 2) - (h / 2 - r)
    dist = math.hypot(max(qx, 0), max(qy, 0)) + min(max(qx, qy), 0) - r
    if d["fade"] > 0:
        a = min(max((dist + d["fade"]) / d["fade"], 0), 1)
        return a * a * (3 - 2 * a)
    return min(max(dist + 0.5, 0), 1)


def main():
    s = shaders()
    picture_fragment = (s["FRAGMENT"].replace("#extension GL_OES_EGL_image_external : require", "")
                        .replace("samplerExternalOES", "sampler2D"))
    corner = s["CORNER_FRAGMENT"]
    programs = {
        "picture": [s["VERTEX"], picture_fragment],
        "corner": [s["CORNER_VERTEX"], corner],
        "label": [s["LABEL_VERTEX"], s["LABEL_FRAGMENT"]],
        # The compiler must be a strict one: the word that took the corners away must fail.
        "reserved word (must fail)": [s["CORNER_VERTEX"], corner.replace("void main() {", "void main() { vec2 half = vec2(0.0);", 1)],
    }
    draws = [
        {"name": "corners with the fade", "program": "corner", "kind": "corner", "w": 260, "h": 260,
         "rect": [0, 0, 260, 260], "radius": 12, "fade": 16},
        {"name": "corners without the fade", "program": "corner", "kind": "corner", "w": 260, "h": 260,
         "rect": [0, 0, 260, 260], "radius": 12, "fade": 0},
        {"name": "corners on a larger surface", "program": "corner", "kind": "corner", "w": 800, "h": 480,
         "rect": [205, 45, 390, 390], "radius": 18, "fade": 24},
        {"name": "label", "program": "label", "kind": "label", "w": 16, "h": 16, "colour": [200, 40, 0, 255]},
    ]
    with tempfile.TemporaryDirectory() as tmp:
        page = os.path.join(tmp, "shaders.html")
        with open(page, "w", encoding="utf-8") as f:
            f.write(PAGE % (json.dumps(programs), json.dumps(draws)))
        cmd = [browser(), "--headless=new", "--no-first-run", "--disable-extensions",
               "--user-data-dir=" + os.path.join(tmp, "profile"), "--use-angle=swiftshader",
               "--enable-unsafe-swiftshader", "--ignore-gpu-blocklist", "--virtual-time-budget=5000",
               "--dump-dom", "file:///" + page.replace("\\", "/").lstrip("/")]
        if platform.system() == "Linux":
            cmd.insert(1, "--no-sandbox")
        run = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=180)
    found = re.search(r'<pre id="out">(.*?)</pre>', run.stdout, re.S)
    if not found or found.group(1) == "pending":
        print(run.stdout[-2000:], run.stderr[-2000:], sep="\n")
        sys.exit("the browser gave no result")
    result = json.loads(html.unescape(found.group(1)))
    if result.get("error"):
        sys.exit("WebGL: " + result["error"])
    print("WebGL:", result.get("renderer"))
    failed = False
    for name, r in result["programs"].items():
        must_fail = "must fail" in name
        good = r["ok"] != must_fail
        failed |= not good
        state = ("refused, as it must" if must_fail else "REFUSED") if not r["ok"] else ("ACCEPTED" if must_fail else "compiles")
        print(f"  {'ok ' if good else 'BAD'} {name}: {state}" + (f" ({r['log']})" if r["log"] and not good else ""))
    for d in draws:
        got = result["draws"].get(d["name"])
        if not got:
            print(f"  BAD {d['name']}: not drawn")
            failed = True
            continue
        raw = bytes.fromhex(got["pixels"])
        red = raw[0::2]
        if d["kind"] == "corner":
            left, bottom, w, h = d["rect"]
            worst = max(abs(red[y * d["w"] + x] - 255 * (1 - expected_alpha(d, x, y)))
                        for y in range(bottom, bottom + h) for x in range(left, left + w))
        else:
            worst = max(max(abs(r - d["colour"][0]) for r in red), max(abs(g - d["colour"][1]) for g in raw[1::2]))
        good = got["error"] == 0 and worst <= TOLERANCE
        failed |= not good
        print(f"  {'ok ' if good else 'BAD'} {d['name']}: largest difference {worst:.1f} of 255, GL error {got['error']}")
    if failed:
        sys.exit("the cluster shaders would not draw as intended on the car")
    print("the cluster shaders compile and draw as intended")


if __name__ == "__main__":
    main()
