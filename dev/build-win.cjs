const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const root = path.resolve(__dirname, '..')
const { version } = require('../package.json')
if (process.platform !== 'win32') throw Error('Windows is required')
const compiler = process.env.MAKENSIS || path.join(process.env['ProgramFiles(x86)'] || process.env.ProgramFiles, 'NSIS', 'makensis.exe')
if (!fs.existsSync(compiler)) throw Error('Install NSIS 3 or set MAKENSIS to its executable path')
const runtime = path.dirname(require('electron'))
const dist = path.join(root, 'dist')
fs.mkdirSync(dist, { recursive: true })
const stage = fs.mkdtempSync(path.join(dist, 'win-'))
fs.cpSync(runtime, stage, { recursive: true, filter: file => path.basename(file) !== 'default_app.asar' })
fs.renameSync(path.join(stage, 'electron.exe'), path.join(stage, 'Lean.exe'))
const app = path.join(stage, 'resources', 'app')
// Include only tracked application resources, never local backups or profiles.
const files = [
  'main.js', 'preload.js', 'package.json', 'LICENSE', 'NOTICE.md',
  'main/shot-scenes.js', 'assets/app.ico', 'assets/lean-avocado.ico', 'assets/lean-avocado.png',
  'data/foods.json', 'data/exercises.json', 'renderer/app.js', 'renderer/index.html', 'renderer/goals.js',
  'renderer/style.css', 'renderer/tips.js', 'renderer/winctl.js',
  'main/gpt.js', 'renderer/gpt-summary.js', 'renderer/gpt.js', 'renderer/gpt.css'
]
for (const file of files) {
  const dest = path.join(app, file)
  fs.mkdirSync(path.dirname(dest), { recursive: true })
  fs.copyFileSync(path.join(root, file), dest)
}
execFileSync(compiler, ['-V2', '-DVERSION=' + version, '-DSTAGE=' + stage, 'setup.nsi'],
  { cwd: root, stdio: 'inherit' })
console.log('Windows application:', stage)
console.log('Installer:', path.join(dist, 'Lean-' + version + '-setup.exe'))
