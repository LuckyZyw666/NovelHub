const assert = require('node:assert/strict');
const vm = require('node:vm');
const script = require('node:fs').readFileSync('bridge.js','utf8');
for (const platform of ['desktop','android']) {
  const sent = [], received = [];
  let emit;
  const post = message => sent.push(message);
  const window = platform === 'android' ? {AndroidBridge:{post}} :
    {chrome:{webview:{postMessage:post,addEventListener(name,fn) {
      assert.equal(name,'message');
      emit = data => fn({data});
    }}}};
  vm.runInNewContext(script, {window});
  const bridge = window.hubBridge;
  assert.equal(bridge.platform,platform);
  bridge.post('so:{"action":"state"}');
  assert.deepEqual(sent,['so:{"action":"state"}']);
  const off = bridge.onMessage(msg => received.push(msg));
  emit ||= window.__hubEmit;
  emit({type:'state'});
  emit('D:/书库');
  off();
  emit('ignored');
  assert.deepEqual(received,[{type:'state'},'D:/书库']);
}
