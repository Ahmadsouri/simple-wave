import fs from "node:fs";

const tag = process.argv[2];
if (!tag || !/^v\d+\.\d+\.\d+$/.test(tag)) {
  throw new Error("Release tags must use vMAJOR.MINOR.PATCH format.");
}

const version = tag.slice(1);
const tauriVersion = JSON.parse(fs.readFileSync("src-tauri/tauri.conf.json", "utf8")).version;
const packageVersion = JSON.parse(fs.readFileSync("package.json", "utf8")).version;
const cargoToml = fs.readFileSync("src-tauri/Cargo.toml", "utf8");
const cargoVersion = cargoToml.match(/^version\s*=\s*"([^"]+)"/m)?.[1];
const androidGradle = fs.readFileSync("android-app/app/build.gradle.kts", "utf8");
const androidVersion = androidGradle.match(/versionName\s*=\s*"([^"]+)"/)?.[1];
const androidVersionCode = Number(androidGradle.match(/versionCode\s*=\s*(\d+)/)?.[1]);

const versions = {
  package: packageVersion,
  Cargo: cargoVersion,
  Tauri: tauriVersion,
  Android: androidVersion,
};
for (const [platform, current] of Object.entries(versions)) {
  if (current !== version) {
    throw new Error(`${platform} version ${current ?? "(missing)"} does not match tag ${tag}.`);
  }
}
if (!Number.isInteger(androidVersionCode) || androidVersionCode < 2) {
  throw new Error("Android versionCode must be an integer of at least 2 for the first signed release.");
}

console.log(`Release tag ${tag} matches all app versions; Android versionCode is ${androidVersionCode}.`);
