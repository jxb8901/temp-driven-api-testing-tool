const assert = require('node:assert/strict');
const test = require('node:test');
const { readSourceReferenceSnapshot } = require('./source-reference-snapshot.cjs');

const referenceId = 'a'.repeat(64);
const authoredPath = '../../SCHEDULED/payload/request.xml';

function createElement(attributes = {}) {
  return {
    isConnected: true,
    tabIndex: attributes.tabIndex ?? 0,
    getAttribute(name) { return attributes[name] ?? null; },
  };
}

function createDocument(state) {
  const content = {
    get isConnected() { return state.connected; },
    querySelectorAll(selector) {
      if (selector === '[data-att-reference]') return state.references;
      if (selector === '.cm-line') return state.lines || [];
      assert.fail(`unexpected selector ${selector}`);
    },
  };
  const panel = {
    hidden: false,
    querySelector(selector) {
      assert.equal(selector, '.att-explorer-source .cm-content');
      return content;
    },
  };
  return {
    querySelector(selector) {
      assert.equal(selector, '#att-explorer-panel-source');
      return panel;
    },
  };
}

test('a remounted Source editor is sampled only after both canonical links are present', () => {
  const state = { connected: false, references: [] };
  const previousDocument = global.document;
  global.document = createDocument(state);
  try {
    assert.equal(readSourceReferenceSnapshot({ referenceId, authoredPath }), null,
      'a transient unmount must not satisfy the snapshot');

    state.connected = true;
    state.references = [
      createElement({ 'data-att-reference': referenceId, 'data-att-file': authoredPath, role: 'link' }),
      createElement({ 'data-att-reference': referenceId, 'data-att-file': authoredPath, role: 'link' }),
    ];
    state.lines = state.references.map(element => ({ contains: candidate => candidate === element }));
    assert.deepEqual(readSourceReferenceSnapshot({ referenceId, authoredPath }), {
      references: [
        { referenceId, authoredPath, role: 'link', tabIndex: 0, line: 1, connected: true },
        { referenceId, authoredPath, role: 'link', tabIndex: 0, line: 2, connected: true },
      ],
    });

    state.references = state.references.slice(0, 1);
    assert.equal(readSourceReferenceSnapshot({ referenceId, authoredPath }), null,
      'partial content after remount must not satisfy the snapshot');
    state.references = [
      createElement({ 'data-att-reference': referenceId, 'data-att-file': authoredPath, role: 'link' }),
      createElement({ 'data-att-reference': 'b'.repeat(64), 'data-att-file': authoredPath, role: 'link' }),
    ];
    assert.equal(readSourceReferenceSnapshot({ referenceId, authoredPath }), null,
      'a later mismatched reference must not satisfy the snapshot');
  } finally {
    if (previousDocument === undefined) delete global.document;
    else global.document = previousDocument;
  }
});
