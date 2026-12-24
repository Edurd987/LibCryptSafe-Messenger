#!/usr/bin/env python3
"""№63г, живой тест отправителя БЕЗ РУК. Только эмулятор emulator-5554.
  scripts/security/live_lost.py          полный сценарий (приложение на ЭМУЛЯТОРЕ обнуляется)
  scripts/security/live_lost.py --again  только открыть и посмотреть, ожило ли застрявшее сообщение"""
import os, re, subprocess, sys, time, xml.etree.ElementTree as ET
E, APP, PEER, NAME = "emulator-5554", "com.libcryptsafe.messenger", "3465-BFC2-71BB-A009", "PhoneA"
MEMO = os.path.expanduser("~/.lcs_live_lost")
Z = float(os.environ.get("SPEED", "1"))

def adb(*a): return subprocess.run(["adb", "-s", E, *a], capture_output=True, text=True, timeout=60).stdout
def nap(s): time.sleep(s * Z)
def stop(m):
    air(False); sys.exit("СТОП: " + m + "\nНа экране: " + " | ".join(n["text"][:40] for n in look() if n["text"].strip()))
def air(on): adb("shell", "cmd", "connectivity", "airplane-mode", "enable" if on else "disable")
def say(n, m): print(f"[{n}/8] {m}", flush=True)

def look():
    for _ in range(6):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        x = adb("exec-out", "cat", "/sdcard/ui.xml")
        try: root = ET.fromstring(x[x.index("<?xml"):])
        except (ValueError, ET.ParseError): nap(1); continue
        out = []
        for n in root.iter("node"):
            b = list(map(int, re.findall(r"-?\d+", n.get("bounds", ""))))
            if len(b) == 4:
                out.append(dict(text=n.get("text", ""), id=n.get("resource-id", "").split("/")[-1],
                                cls=n.get("class", "").split(".")[-1], x=(b[0]+b[2])//2, y=(b[1]+b[3])//2))
        return out
    return []

def find(f): return [n for n in look() if f(n)]
def wait(f, sec, what):
    end = time.time() + max(sec * Z, 3)
    while time.time() < end:
        r = find(f)
        if r: return r[0]
        nap(1)
    stop("не дождался: " + what)
def tap(n): adb("shell", "input", "tap", str(n["x"]), str(n["y"])); nap(1.5)
def typ(s): adb("shell", "input", "text", s); nap(1)
def has(s): return lambda n: s.lower() in n["text"].lower()
def eq(*s): return lambda n: n["text"].strip().lower() in s
def launch(): adb("shell", "monkey", "-p", APP, "-c", "android.intent.category.LAUNCHER", "1"); nap(4)

def online():
    end = time.time() + max(120 * Z, 5); told = False
    while time.time() < end:
        ui = look()
        if any("connected to server" in n["text"].lower() for n in ui): return
        b = next((n for n in ui if n["text"].strip().lower() in ("allow", "ok", "continue", "next", "got it", "start")), None)
        if b: tap(b)
        elif not told: print("      жду «Connected to server» (если эмулятор что-то спрашивает — ответь там сам)"); told = True
        nap(2)
    stop("нет связи с сервером")

def open_chat():
    tap(wait(eq("contacts"), 20, "вкладка Contacts"))
    tap(wait(has(NAME), 20, "контакт " + NAME))
    wait(lambda n: n["cls"] == "EditText", 20, "поле ввода чата")

def watch(msg, sec):
    """Что стоит рядом с сообщением через sec секунд; выходит раньше, если галочка появилась."""
    if not find(lambda n: n["text"].startswith(msg)): open_chat()
    seen, end = None, time.time() + max(sec * Z, 3)
    while time.time() < end:
        r = find(lambda n: n["text"].startswith(msg) and n["cls"] != "EditText")
        t = r[0]["text"] if r else "(сообщения нет на экране)"
        if t != seen: seen = t; print("      на экране:", t, flush=True)
        if "✓" in t: break   # одной хватает: релей принял (незнакомцу ✓✓ не шлют)
        nap(2)
    return seen

def verdict(t):
    log = [l for l in adb("logcat", "-d").splitlines() if re.search(r"UPLINK|RELAY_OK|X3DH_SEND|RECOVER", l)]
    print("\n--- лог приложения"); print("\n".join(log) or "(пусто)")
    if "✓" in t: print("\nУШЛО: сообщение пережило смерть процесса"); return 0
    if any("RELAY_OK" in l and "service rows=1" in l for l in log):   # правда — в логе, экран может отстать
        print("\nУШЛО, НО ЭКРАН НЕ ОБНОВИЛСЯ: релей принял, а рядом с сообщением всё ещё часы"); return 2
    print("\nПОТЕРЯ: процесс умер, и сообщение так и не отправлено"); return 1

if adb("get-state").strip() != "device": sys.exit("СТОП: эмулятор не запущен")
if "--again" in sys.argv:
    if not os.path.exists(MEMO): sys.exit("СТОП: сначала полный сценарий без --again")
    msg = open(MEMO).read().strip(); air(False)
    print("Смотрю, что стало с", msg); adb("shell", "am", "force-stop", APP); adb("logcat", "-c"); launch(); online()
    sys.exit(verdict(watch(msg, 60)))

say(1, "обнуляю приложение на эмуляторе"); air(False); adb("shell", "pm", "clear", APP)
say(2, "открываю, жду сервер"); launch(); online()
say(3, f"добавляю контакт {PEER}")
tap(wait(eq("contacts"), 20, "вкладка Contacts"))
tap(wait(lambda n: n["cls"] == "Button" and "add contact" in n["text"].lower(), 20, "кнопка ADD CONTACT"))
wait(eq("save"), 20, "окно контакта")
f = find(lambda n: n["cls"] == "EditText")
if len(f) < 2: stop("нет двух полей в окне контакта")
tap(f[0]); typ(NAME); f = find(lambda n: n["cls"] == "EditText"); tap(f[1]); typ(PEER)
tap(wait(eq("save"), 10, "кнопка SAVE")); open_chat()
say(4, "выключаю сеть"); air(True)
wait(has("reconnecting"), 90, "Reconnecting")
msg = "lost" + time.strftime("%H%M%S"); open(MEMO, "w").write(msg)
say(5, "пишу и отправляю " + msg)
tap(wait(lambda n: n["cls"] == "EditText", 10, "поле ввода")); typ(msg)
tap(wait(lambda n: n["id"] == "btn_send" or n["text"].strip() == "▶", 10, "кнопка отправки"))
b = wait(lambda n: n["text"].startswith(msg) and n["cls"] != "EditText", 15, "пузырь сообщения")
print("      на экране:", b["text"])
say(6, "убиваю процесс"); adb("shell", "am", "force-stop", APP)
if adb("shell", "pidof", APP).strip(): stop("процесс жив")
say(7, "включаю сеть, открываю приложение"); adb("logcat", "-c"); air(False); nap(8); launch(); online()
say(8, "жду до 60 секунд, уйдёт ли само"); sys.exit(verdict(watch(msg, 60)))
