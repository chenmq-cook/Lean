// 无边框窗口控件：最小化 / 最大化 / 关闭，以及顶栏双击最大化
;(function () {
  var ctl = window.lean && window.lean.windowCtl
  var box = document.getElementById('winControls')
  if (!ctl || !box) { if (box) box.style.display = 'none'; return }
  var maxBtn = document.getElementById('winMax')
  var svgMax = '<svg viewBox="0 0 16 16"><rect x="3.5" y="3.5" width="9" height="9" /></svg>'
  var svgRestore = '<svg viewBox="0 0 16 16"><path d="M5.5 5.5v-2h7v7h-2" /><rect x="3.5" y="5.5" width="7" height="7" /></svg>'
  function render(maxed) {
    maxBtn.innerHTML = maxed ? svgRestore : svgMax
    maxBtn.title = maxed ? '还原' : '最大化'
  }
  document.getElementById('winMin').addEventListener('click', function () { ctl.minimize() })
  document.getElementById('winClose').addEventListener('click', function () { ctl.close() })
  maxBtn.addEventListener('click', function () { ctl.toggleMaximize().then(render) })
  ctl.isMaximized().then(render)
  ctl.onMaxState(render)
  function onDbl(e) {
    if (e.target.closest('button, select, input, .datepop, .win-controls')) return
    ctl.toggleMaximize().then(render)
  }
  var caption = document.getElementById('windowDrag')
  if (caption) caption.addEventListener('dblclick', onDbl)
  var topbar = document.querySelector('.topbar')
  if (topbar) topbar.addEventListener('dblclick', onDbl)
  var brand = document.querySelector('.brand')
  if (brand) brand.addEventListener('dblclick', onDbl)
})()
