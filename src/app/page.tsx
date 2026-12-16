import { createHash } from "node:crypto";
import { readFileSync, statSync } from "node:fs";
import path from "node:path";

export const dynamic = "force-static";

const APK_PATH = "/downloads/freefall-debug.apk";

function apkInfo(): { sha256: string; sizeMb: string } | null {
  try {
    const file = path.join(process.cwd(), "public", "downloads", "freefall-debug.apk");
    const buf = readFileSync(file);
    return {
      sha256: createHash("sha256").update(buf).digest("hex"),
      sizeMb: (statSync(file).size / (1024 * 1024)).toFixed(1),
    };
  } catch {
    return null;
  }
}

const steps = [
  ["Download", "Open this page on your phone and tap the download button (or build it yourself: see README.md)."],
  ["Install", "Open the downloaded file. Android asks to allow installs from your browser/files app: allow it once. Debug-signed build, so Play Protect may warn: choose Install anyway."],
  ["Allow restricted settings", "Android 13+: Settings > Apps > Freefall > ⋮ (top right) > Allow restricted settings. Without this the Accessibility switch is greyed out."],
  ["Grant permissions", "Open Freefall. The Setup tab walks you through Accessibility, Display over other apps, Notifications and Microphone, with a button that jumps to each settings screen."],
  ["Configure the model provider", "Settings > Base URL + API key > Save & fetch models. The newest vision-capable model is selected automatically."],
  ["Try it safely", "Keep Dry-run on first. Say or type \"open Settings\". Then arm Live mode when you trust it."],
];

const safety = [
  "Dry-run is the default: plans on your real screen, touches nothing.",
  "Live mode needs an explicit \"Arm Live mode\" confirmation.",
  "Asks first before send / delete / pay / passwords. Unanswered = denied.",
  "STOP: floating button, notification action, in-app button, or Volume-Down twice.",
  "Touching the screen while it works pauses it. One task at a time.",
];

export default function HomePage() {
  const info = apkInfo();
  return (
    <main className="min-h-screen bg-[#0b1020] px-5 py-10 text-slate-100">
      <div className="mx-auto max-w-2xl">
        <p className="text-sm font-semibold uppercase tracking-widest text-[#5b8cff]">Freefall for Android</p>
        <h1 className="mt-3 text-4xl font-bold leading-tight">Talk or type. Your phone does it.</h1>
        <p className="mt-4 text-slate-400">
          An Android port of the open-source Freefall voice-and-screen agent. It sees your screen through the accessibility
          service, plans with any OpenAI-compatible model (Captus Compute configurable in-app) and acts with taps, swipes and typing,
          behind a safety gate and an always-reachable emergency stop.
        </p>

        <section className="mt-8 rounded-2xl bg-[#141b2e] p-6">
          {info ? (
            <>
              <a
                href={APK_PATH}
                download
                className="block rounded-xl bg-[#5b8cff] px-6 py-4 text-center text-lg font-bold text-white"
              >
                Download freefall-debug.apk ({info.sizeMb} MB)
              </a>
              <p className="mt-3 break-all text-xs text-slate-400">SHA-256: {info.sha256}</p>
            </>
          ) : (
            <p className="text-amber-300">
              The APK is not bundled in this deployment. Build it with <code>cd android &amp;&amp; ./gradlew assembleDebug</code> or
              download the <code>freefall-debug-apk</code> artifact from the GitHub Actions workflow.
            </p>
          )}
          <p className="mt-3 text-xs text-slate-500">Android 11+ (API 30). Debug-signed with a public key: for personal use, not Play Store.</p>
        </section>

        <h2 className="mt-10 text-xl font-semibold">Install in 6 steps</h2>
        <ol className="mt-4 space-y-3">
          {steps.map(([title, body], i) => (
            <li key={title} className="rounded-xl bg-[#141b2e] p-4">
              <p className="font-semibold">
                <span className="mr-2 text-[#5b8cff]">{i + 1}.</span>
                {title}
              </p>
              <p className="mt-1 text-sm text-slate-400">{body}</p>
            </li>
          ))}
        </ol>

        <h2 className="mt-10 text-xl font-semibold">Safety</h2>
        <ul className="mt-4 list-disc space-y-2 pl-5 text-sm text-slate-300">
          {safety.map((s) => (
            <li key={s}>{s}</li>
          ))}
        </ul>

        <h2 className="mt-10 text-xl font-semibold">Honest status</h2>
        <p className="mt-3 text-sm text-slate-400">
          Built, unit-tested (59 tests) and lint-checked. It has <strong className="text-slate-200">not</strong> been run on a physical phone yet, and the
          Captus Compute endpoint could not be verified from the build environment: see <code>TESTING.md</code> and <code>BLOCKERS.md</code>.
        </p>
        <p className="mt-6 text-xs text-slate-600">MIT. Port of github.com/walidboulanouar/freefall (see NOTICE.md).</p>
      </div>
    </main>
  );
}
