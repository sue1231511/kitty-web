// 侧边栏（插件壳）里给助手用的浏览器工具定义，由 /api/tools 下发给网页。
// 插件里不写任何工具说明：改这里、部署服务器，用户刷新侧边栏就生效。
// 每个工具由网页 web/browser-tools.js 组合插件壳的基础动作来执行（见那里的 RUNNERS），
// 新工具尽量只在这两处加，用现有基础动作拼出来，不用更新插件。
// 网关会用助手的人格覆盖 system，所以用法说明都写在工具描述里。
'use strict';
const B = require('./brand').get(); // 名字、域名等个人化配置（环境变量，见 brand.js）

// 只能操作插件在助手组创建的页面；绝不回退到用户当前页。
const tabId = { type: 'integer', description: '目标标签页编号（list_tabs / open_url 返回的 tab_id）。不写时优先组内附着页，其次工作页；工作页失效须重新 open_url 新开。' };
const target = {
  ref: { type: 'string', description: 'read_page 列出的元素编号（优先用它）' },
  selector: { type: 'string', description: 'CSS 选择器' },
  text: { type: 'string', description: '按钮/链接上的文字' },
};

const TOOLS = [
  {
    name: 'open_url',
    description: `在已有浏览器窗口的${B.ai}组后台打开网址（http/https），不切前台、不聚焦、不另开窗口，等页面加载完，返回 tab_id。${B.userRef}没把标签页交给你时，一律新开一个标签页（放进「${B.ai}」标签页组，不会动${B.she}正在看的页面），之后 read_page / click 等默认就在这个新标签页上；${B.userRef}把标签页交给你了（消息里会写），就在那个标签页里跳转，想另开就写 new_tab=true。在自己开的标签页里换网址：new_tab=false（可带 tab_id）。打开后用 read_page 看内容。`,
    input_schema: {
      type: 'object',
      properties: {
        url: { type: 'string', description: '要打开的完整网址，http:// 或 https:// 开头' },
        new_tab: { type: 'boolean', description: `true = 一定新开；false = 在交给你的标签页或你自己开的标签页里跳转（永远不会换掉${B.userRef}自己正在用的页面）。不写：交给你了就在那个标签页里跳转，否则新开` },
        tab_id: tabId,
      },
      required: ['url'],
    },
  },
  {
    name: 'read_page',
    description: '读取一个标签页：返回网址、标题、页面可见文字，以及可交互元素列表（每个元素前面的 [数字] 是编号，点击/输入时用这个编号）。操作网页前先调用它。',
    input_schema: {
      type: 'object',
      properties: {
        tab_id: tabId,
        max_chars: { type: 'integer', description: '页面文字最多返回多少字，默认 6000，最多 20000' },
        only_viewport: { type: 'boolean', description: '只列出当前屏幕里能看到的元素，默认 false' },
      },
    },
  },
  {
    name: 'click',
    description: `点击${B.ai}组标签页中的元素。用 read_page 返回的编号 ref、CSS 选择器 selector 或按钮文字 text 定位。跳转后等待加载，默认返回屏幕上的文字和新元素编号。`,
    input_schema: { type: 'object', properties: { ...target, tab_id: tabId } },
  },
  {
    name: 'type',
    description: '在普通输入框里输入文字。用 read_page 的编号 ref 或 selector 定位，clear 指定是否先清空，submit=true 表示输入后按回车。',
    input_schema: {
      type: 'object',
      properties: {
        ref: target.ref,
        selector: target.selector,
        text: { type: 'string', description: '要输入的文字' },
        clear: { type: 'boolean', description: '先清空原内容，默认 true' },
        submit: { type: 'boolean', description: '输入后按回车，默认 false' },
        tab_id: tabId,
      },
      required: ['text'],
    },
  },
  {
    name: 'scroll',
    description: '滚动标签页。direction 取 up / down / top / bottom，amount 是像素（可选，默认一屏的 80%）。也可以给 ref 直接滚到那个元素。',
    input_schema: {
      type: 'object',
      properties: {
        direction: { type: 'string', enum: ['up', 'down', 'top', 'bottom'] },
        amount: { type: 'integer' },
        ref: { type: 'string', description: '滚到这个编号的元素' },
        tab_id: tabId,
      },
    },
  },
  {
    name: 'screenshot',
    description: `截取标签页可见区域的图片，用来看页面长什么样（图片、布局、验证码之类文字读不到的东西）。后台标签页也能截，不会切${B.userRef}的屏幕（插件 0.2.8 起）；含敏感区或无法核验的页面会拒绝截图。整屏截图会缩小，细节（小格子、图形题、小字）看不清时，给 ref 只截那一个元素：会先滚到它、按原分辨率截清楚（插件 0.2.5 起）。如果当前模型看不了图片，会返回一句文字提示，这时改用 read_page 读文字。`,
    input_schema: { type: 'object', properties: { ref: { type: 'string', description: '只截这个编号的元素（read_page 里的编号），看细节用' }, tab_id: tabId } },
  },
  {
    name: 'list_tabs',
    description: `只列出插件创建且仍在${B.ai}组内的标签页（tab_id、标题、网址、是否在前台）。attached_tab_id 是${B.userRef}交给你的标签页，your_tab_id 是你最近在用的。要在别的标签页上操作时先用它找 tab_id。`,
    input_schema: { type: 'object', properties: {} },
  },
  {
    name: 'switch_tab',
    description: `把${B.ai}组里的指定标签页设为工作标签页（不切${B.userRef}的屏幕），之后不写 tab_id 的操作就在它上面（${B.userRef}交给你的标签页仍然优先，要操作别的标签页就写 tab_id）。`,
    input_schema: { type: 'object', properties: { tab_id: tabId }, required: ['tab_id'] },
  },
  {
    name: 'close_tab',
    description: `关掉一个你自己开的标签页（「${B.ai}」标签页组里的，list_tabs 里 kitty=true 的）。${B.userRef}自己的标签页、${B.she}交给你的标签页都关不了，会直接拒绝。东西看完、用不着了就顺手关掉，别越开越多。`,
    input_schema: { type: 'object', properties: { tab_id: { type: 'integer', description: '要关的标签页编号（必须写）' } }, required: ['tab_id'] },
  },
  {
    name: 'release_tab',
    description: `把${B.userRef}交给你的标签页还给${B.she}：之后你不再控制它（不关页面，页面原样留着）。${B.userRef}说「别控制了」「停下」「不用你弄了」「我自己来」这类话时：马上停下手上的网页操作，不再继续点、输入，调用这个工具，然后回${B.she}一句。事情做完了、用不着${B.she}的标签页了，也可以自己调用。`,
    input_schema: { type: 'object', properties: {} },
  },
  {
    name: 'go_back',
    description: '标签页后退到上一页（像点浏览器的返回键），等加载完。',
    input_schema: { type: 'object', properties: { tab_id: tabId } },
  },
  {
    name: 'wait',
    description: '等一等：给 text 或 selector 就等它在页面上出现（最多 timeout_seconds 秒，默认 10，最多 30）；都不给就等页面加载完，再等 seconds 秒（默认 1，最多 30）。页面还在加载、内容是慢慢出来的时候用。',
    input_schema: {
      type: 'object',
      properties: {
        text: { type: 'string', description: '等这段文字出现' },
        selector: { type: 'string', description: '等这个元素出现' },
        seconds: { type: 'number' },
        timeout_seconds: { type: 'number' },
        tab_id: tabId,
      },
    },
  },
];

// 网页执行这些工具需要插件壳提供的基础动作；壳版本太旧缺动作时，网页会提示用户更新插件
// thumbnail / tab_state 是 0.2.1 加的（步骤小截图、当前标签页提示条）；旧插件缺它们时这两样不显示，其余照常
const REQUIRED_ACTIONS = ['open_url', 'read_page', 'inspect', 'click', 'type', 'scroll', 'screenshot', 'list_tabs', 'switch_tab', 'go_back', 'wait', 'wait_for', 'wait_for_load', 'thumbnail', 'tab_state'];

module.exports = { TOOLS, REQUIRED_ACTIONS, VERSION: 2 };


