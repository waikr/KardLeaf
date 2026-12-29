import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { before, after, test } from 'node:test';

const { chromium } = createRequire(import.meta.url)(process.env.PLAYWRIGHT_MODULE || 'playwright');
const source = readFileSync(new URL('../main/java/com/kangle/kardleaf/ui/MarkdownMindMapScreen.kt', import.meta.url), 'utf8');
const html = source.match(/<!doctype html>[\s\S]*?<\/html>/)[0]
  .replace(/\$\{if \(isDark\) ".*?" else "(.*?)"\}/g, '$1')
  .replace('$dark', 'false').replace('$themeKey', 'plain');
let browser;
before(async () => { browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH || undefined }); });
after(async () => { await browser?.close(); });

async function open(t) {
  const page = await browser.newPage({ viewport: { width: 412, height: 800 } });
  page.setDefaultTimeout(4000);
  t.after(() => page.close());
  await page.setContent(html);
  await page.evaluate(() => {
    window.calls = [];
    window.KardLeafMindMap = {
      onNodeMove: (...args) => calls.push(args.slice(0, 3)),
      onNodeRename: (...args) => calls.push(args),
    };
    window.loadTree = rows => KardLeafMindMapUpdate({ text: '出行计划' },
      rows.map(([depth, text], i) => ({ depth, text, index: i + 1 })));
    loadTree([[1, '交通'], [2, '周末往返车票及接送安排'], [1, '住宿'], [2, '房型'], [2, '预算'], [1, '购物'], [2, '伴手礼']]);
  });
  await page.waitForFunction(() => viewport.hasAttribute('transform'));
  return page;
}

async function preview(page, folded) {
  const { from, to } = await page.evaluate(folded => {
    const target = folded ? nodes[3] : nodes[4];
    const project = ({ x, y }) => ({ x: tx + x * scale, y: ty + y * scale });
    return { from: project(nodeCenter(nodes[2])), to: project({
      x: target.x + target.width - 12, y: folded ? nodeCenter(target).y : target.y - 12,
    }) };
  }, folded);
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.waitForSelector('.node.dragging');
  await page.mouse.move(to.x, to.y);
  await page.waitForFunction(() => dropIntent?.parent === nodes[3]);
  const path = await page.locator('.dropPreviewLink').getAttribute('d');
  await page.mouse.up();
  return path.match(/-?[\d.]+/g).map(Number);
}

for (const theme of ['plain', 'xmind']) {
  test(theme + ' 左侧同级预览按长节点的右边缘对齐', async t => {
    const page = await open(t);
    await page.evaluate(theme => { applyNodeTheme(theme); toggleLayoutMode(); }, theme);
    await page.waitForFunction(() => visibleNodes.every(n => n.x === n.layoutX && n.y === n.layoutY));
    const [start, , hinge, , end] = await preview(page, false);
    assert.deepEqual(await page.evaluate(() => calls), [[2, 3, 0]]);
    assert.equal(start - end, 28);
    assert.equal(hinge, start - 14);
  });

  test(theme + ' 折叠分支的预览居中，松手仍追加在所有子节点之后', async t => {
    const page = await open(t);
    await page.evaluate(theme => { applyNodeTheme(theme); toggleCollapse(nodes[3]); }, theme);
    await page.waitForFunction(() => visibleNodes.every(n => n.y === n.layoutY));
    const [, startY, , endY] = await preview(page, true);
    assert.deepEqual(await page.evaluate(() => calls), [[2, 3, 2]]);
    assert.equal(startY, endY);
  });
}

test('换向和改名时，动画首帧的线从正确一侧接到子节点', async t => {
  const page = await open(t);
  const gaps = await page.evaluate(() => {
    function gap() {
      const [x, , , , end] = linksLayer.children[2].getAttribute('d').match(/-?[\d.]+/g).map(Number);
      return x - end;
    }
    toggleLayoutMode();
    const first = gap();
    loadTree([[1, '交通'], [2, '周末往返车票及接送安排'], [1, '住宿及周边配套服务'], [2, '房型']]);
    const child = linksLayer.children[3].getAttribute('d').match(/-?[\d.]+/g).map(Number);
    return [first, gap(), child[0] - child[4]];
  });
  assert.deepEqual(gaps, [28, 28, 28]);
});

for (const action of ['layoutToggle', 'collapseAll', 'theme', 'outline']) {
  test('未完成改名时只提交一次再刷新 ' + action, async t => {
    const page = await open(t);
    await page.evaluate(() => KardLeafMindMapBeginRename(4));
    await page.locator('.nodeEditor').fill('双床房');
    // Some WebViews remove the input without delivering blur.
    await page.evaluate(() => document.querySelector('.nodeEditor')
      .addEventListener('blur', e => e.stopImmediatePropagation(), { capture: true }));
    if (action === 'theme') await page.evaluate(() => applyNodeTheme('xmind'));
    else if (action === 'outline') await page.evaluate(() => KardLeafMindMapSelectNode(1));
    else await page.click('#' + action);
    assert.deepEqual(await page.evaluate(() => calls), [[4, '双床房']]);
    assert.equal(await page.locator('.nodeEditor').count(), 0);
    const rootVisible = await page.evaluate(() => {
      const renamed = nodesData.map(n => n.index === 4 ? { ...n, text: '双床房' } : n);
      KardLeafMindMapUpdate(rootData, renamed);
      return tx >= 0 && root.width * scale + tx <= innerWidth;
    });
    assert.equal(rootVisible, true);
    if (action === 'layoutToggle') {
      assert.equal(await page.evaluate(() => tx + root.width * scale / 2), 206);
    }
  });
}

test('同名分支在不同父节点下分别保持折叠，删除后不转移到另一支', async t => {
  const page = await open(t);
  const states = await page.evaluate(() => {
    const branch = name => [[1, name], [2, '行程'], [3, '门票']];
    const rows = [...branch('春季'), ...branch('秋季')];
    loadTree(rows);
    toggleCollapse(nodes[2]);
    loadTree([[1, '冬季'], ...rows]);
    const folded = [...collapsedKeys];
    loadTree(branch('秋季'));
    return [folded, [...collapsedKeys]];
  });
  assert.deepEqual(states, [['行程|2|1'], []]);
});

test('两个添加按钮的读屏名称对应实际动作', async t => {
  const page = await open(t);
  const actions = await page.evaluate(() => {
    KardLeafMindMap.onNodeAddChild = () => calls.push('添加子节点');
    KardLeafMindMap.onNodeAddSibling = () => calls.push('添加同级节点');
    selectNode(nodes[1]);
    return [...nodeActions.querySelectorAll('button:not(.danger)')].map(button => {
      button.click();
      return [button.getAttribute('aria-label'), calls.pop()];
    });
  });
  for (const [label, action] of actions) assert.equal(label, action);
});

test('新增被拒绝时仍能确认正在输入的标题，原分支保持折叠', async t => {
  const page = await open(t);
  const result = await page.evaluate(() => {
    toggleCollapse(nodes[3]);
    beginInlineRename(nodes[3]);
    document.querySelector('.nodeEditor').value = '酒店';
    KardLeafMindMap.onNodeAddChild = (...args) => calls.push(args);
    runNodeAction('addSibling');
    KardLeafMindMapCommitInlineRename();
    return { calls, folded: collapsedKeys.has(nodes[3].key) };
  });
  assert.deepEqual(result, { calls: [[3, '输入文本', 3, '酒店'], [3, '酒店']], folded: true });
});

test('新增成功时一次应用改名与插入，展开并编辑新节点', async t => {
  const page = await open(t);
  const result = await page.evaluate(() => {
    toggleCollapse(nodes[3]);
    beginInlineRename(nodes[3]);
    document.querySelector('.nodeEditor').value = '酒店';
    KardLeafMindMap.onNodeAddChild = (...args) => calls.push(args);
    runNodeAction('addSibling');
    loadTree([[1, '交通'], [2, '周末往返车票及接送安排'], [1, '酒店'], [2, '房型'], [2, '预算'], [2, '输入文本']]);
    KardLeafMindMapBeginRename(6);
    return [calls, document.querySelector('.nodeEditor')?.value, visibleNodes.length];
  });
  assert.deepEqual(result, [[[3, '输入文本', 3, '酒店']], '输入文本', 7]);
});

test('折叠分支拖入后未收到更新，回到原位且不展开', async t => {
  const page = await open(t);
  await page.evaluate(() => toggleCollapse(nodes[3]));
  await page.waitForFunction(() => visibleNodes.every(n => n.y === n.layoutY));
  await preview(page, true);
  await page.waitForFunction(() => !committedDrag);
  const [folded, restored, links] = await page.evaluate(() => [
    collapsedKeys.has(nodes[3].key),
    visibleNodes.every(n => n.x === n.layoutX && n.y === n.layoutY),
    linksLayer.children.length,
  ]);
  assert.deepEqual([folded, restored, links], [true, true, 5]);
});

test('长按反馈后移动三像素即拖动节点，画布不动', async t => {
  const page = await open(t);
  const from = await page.evaluate(() => {
    KardLeafMindMap.onLongPress = () => calls.push(drag.mode);
    const center = nodeCenter(nodes[1]);
    return { x: tx + center.x * scale, y: ty + center.y * scale, tx, ty };
  });
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.waitForFunction(() => calls.length);
  await page.mouse.move(from.x + 3, from.y);
  assert.deepEqual(await page.evaluate(() => [calls, tx, ty, Math.round((nodes[1].x - nodes[1].layoutX) * scale)]),
    [['node'], from.tx, from.ty, 3]);
  await page.mouse.up();
});

test('短标题自适应，编辑伸缩保留焦点，组词回车不提交', async t => {
  const page = await open(t);
  await page.evaluate(() => {
    KardLeafMindMapUpdate({ text: '春' }, [{ depth: 1, index: 1, text: '花' }]);
    applyNodeTheme('xmind');
  });
  assert.ok(await page.evaluate(() => root.width < 60 && nodes[1].width < 60));
  assert.equal(await page.locator('.node:not(.root) text').getAttribute('text-anchor'), 'middle');
  await page.evaluate(() => beginInlineRename(nodes[1]));
  const input = page.locator('.nodeEditor');
  await input.focus();
  const before = await page.evaluate(() => nodes[1].width);
  await input.fill('春日赏花计划');
  assert.ok(await page.evaluate(() => nodes[1].width > 100));
  await input.dispatchEvent('keydown', { key: 'Enter', isComposing: true });
  await input.fill('春');
  assert.deepEqual(await page.evaluate(() => [nodes[1].width, document.activeElement.className, calls]), [before, 'nodeEditor', []]);
  await input.press('Escape');
  assert.equal(await page.locator('.node:not(.root) text').textContent(), '花');
});

test('背景独立于节点配色，导出 PNG 含屏幕外节点且不改变视口', async t => {
  const page = await open(t);
  await page.click('#themeMenu');
  await page.click('[data-background="cream"]');
  await page.click('#themeMenu');
  await page.click('[data-theme="xmind"]');
  assert.equal(await page.evaluate(() => getComputedStyle(document.body).backgroundColor), 'rgb(255, 246, 223)');
  const result = await page.evaluate(async () => {
    tx = 1300; ty = 1500; scale = 2; setTransform();
    const bounds = mapBounds();
    const last = visibleNodes.at(-1);
    KardLeafMindMap.onExportImage = data => calls.push(data);
    await exportMap();
    const png = new Image();
    png.src = 'data:image/png;base64,' + calls[0];
    await png.decode();
    const canvas = document.createElement('canvas');
    canvas.width = png.width;
    canvas.height = png.height;
    const ctx = canvas.getContext('2d');
    ctx.drawImage(png, 0, 0);
    const pixel = (x, y) => [...ctx.getImageData(x, y, 1, 1).data];
    return [calls[0].startsWith('iVBOR'), pixel(0, 0),
      pixel((last.x - bounds.minX + 34) * 3, (last.y - bounds.minY + 34) * 3),
      tx, ty, scale];
  });
  assert.deepEqual(result, [true, [255, 246, 223, 255], [252, 246, 214, 255], 1300, 1500, 2]);
});

test('大纲定位会展开祖先并把大图中的目标放到可读位置', async t => {
  const page = await open(t);
  const result = await page.evaluate(() => {
    loadTree(Array.from({ length: 60 }, (_, i) => [i % 2 + 1, '项目' + i]));
    toggleCollapse(nodes[59]);
    KardLeafMindMapSelectNode(60);
    const center = nodeCenter(nodes[60]);
    return [collapsedKeys.size, selectedKey === nodes[60].key, scale,
      center.x * scale + tx, center.y * scale + ty];
  });
  assert.deepEqual(result, [0, true, 1, 206, 400]);
});
