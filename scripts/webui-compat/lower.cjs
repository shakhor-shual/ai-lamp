const { readFileSync, writeFileSync, mkdirSync } = require("node:fs");
const path = require("node:path");
const { transform } = require("lightningcss");
const esbuild = require("esbuild");

const [source, output, ...entryPoints] = process.argv.slice(2);
esbuild.buildSync({
  entryPoints: entryPoints.filter((file) => file.endsWith(".js")),
  outbase: source,
  outdir: output,
  target: "chrome83",
  minify: true,
  keepNames: true,
  legalComments: "inline",
  logLevel: "error",
});

for (const filename of entryPoints.filter((file) => file.endsWith(".css"))) {
  const { code } = transform({
    filename,
    code: readFileSync(filename),
    targets: { chrome: 83 << 16 },
    minify: true,
  });
  const destination = path.join(output, path.relative(source, filename));
  mkdirSync(path.dirname(destination), { recursive: true });
  writeFileSync(destination, code);
}
