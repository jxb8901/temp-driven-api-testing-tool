function readSourceReferenceSnapshot(expected) {
  const panel = document.querySelector('#att-explorer-panel-source');
  const content = panel?.querySelector('.att-explorer-source .cm-content');
  if (!panel || panel.hidden || !content?.isConnected) return null;

  const elements = Array.from(content.querySelectorAll('[data-att-reference]'));
  if (elements.length !== 2) return null;
  const lines = Array.from(content.querySelectorAll('.cm-line'));
  const references = elements.map(element => ({
    referenceId: element.getAttribute('data-att-reference'),
    authoredPath: element.getAttribute('data-att-file'),
    role: element.getAttribute('role'),
    tabIndex: element.tabIndex,
    line: lines.findIndex(line => line.contains(element)) + 1,
    connected: element.isConnected,
  }));
  if (references.some(reference => !reference.connected
    || reference.referenceId !== expected.referenceId
    || reference.authoredPath !== expected.authoredPath
    || reference.role !== 'link'
    || reference.tabIndex !== 0
    || reference.line < 1)) return null;

  return { references };
}

module.exports = { readSourceReferenceSnapshot };
