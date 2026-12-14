import { afterEach, describe, expect, it } from 'vitest';
import { applyUiLocale, detectUiLocale, readUiLocale, readUiLocalePreference, saveUiLocalePreference, translateUiMessage } from './uiLocale';

describe('Studio language preference', () => {
  afterEach(() => {
    saveUiLocalePreference('browser');
    applyUiLocale('en');
    document.body.replaceChildren();
  });

  it('detects Traditional Chinese browsers and keeps Simplified Chinese on English', () => {
    expect(detectUiLocale(['zh-HK', 'en-US'])).toBe('zh-Hant');
    expect(detectUiLocale(['zh-CN', 'en-US'])).toBe('en');
    expect(detectUiLocale(['en-US'])).toBe('en');
  });

  it('translates accessible Run confirmation prompts', () => {
    expect(translateUiMessage('Confirm Run', 'zh-Hant')).toBe('確認執行');
    expect(translateUiMessage('Run checkout now?', 'zh-Hant')).toBe('現在要執行 checkout 嗎？');
    expect(translateUiMessage('Run Test Case payments.C1 now?', 'zh-Hant')).toBe('現在要執行測試案例 payments.C1 嗎？');
  });

  it('stores explicit choices and restores browser default when cleared', () => {
    expect(readUiLocalePreference()).toBe('browser');
    saveUiLocalePreference('zh-Hant');
    expect(readUiLocalePreference()).toBe('zh-Hant');
    expect(readUiLocale()).toBe('zh-Hant');
    saveUiLocalePreference('browser');
    expect(readUiLocalePreference()).toBe('browser');
    expect(localStorage.getItem('att-ui-language')).toBeNull();
  });

  it('translates rendered text and accessibility labels while leaving source code intact', () => {
    const section = document.createElement('section');
    section.innerHTML = '<button aria-label="Search pages">Dashboard</button><p>Recent jobs</p><p>Recent outcomes</p>'
      + '<p>Nonterminal jobs in the returned rows</p><p>Counts from the latest 100 job rows returned by the Server</p><p>PASS</p><pre>Dashboard</pre>';
    document.body.append(section);

    applyUiLocale('zh-Hant');

    expect(section.querySelector('button')?.textContent).toBe('儀表板');
    expect(section.querySelector('button')?.getAttribute('aria-label')).toBe('搜尋頁面');
    expect([...section.querySelectorAll('p')].map(node => node.textContent)).toEqual([
      '近期工作', '近期結果', '回傳資料中的未終結工作', '伺服器回傳的最近 100 筆工作統計', '通過',
    ]);
    expect(section.querySelector('pre')?.textContent).toBe('Dashboard');
    expect(document.documentElement.lang).toBe('zh-Hant');

    applyUiLocale('en');
    expect(section.querySelector('button')?.textContent).toBe('Dashboard');
    expect(section.querySelector('button')?.getAttribute('aria-label')).toBe('Search pages');
    expect([...section.querySelectorAll('p')].map(node => node.textContent)).toEqual([
      'Recent jobs', 'Recent outcomes', 'Nonterminal jobs in the returned rows',
      'Counts from the latest 100 job rows returned by the Server', 'PASS',
    ]);
  });

  it('translates active read-only Package catalogs and record controls', () => {
    const section = document.createElement('section');
    section.innerHTML = '<h2>File catalog</h2><label>Filter files<input type="search" aria-label="Path, resource, or action" placeholder="Path, resource, or action"></label>'
      + '<p>read-only access</p><h2>Descriptors</h2><p>Read-only Package descriptor and record inspection.</p>'
      + '<label>Search descriptors<input type="search" aria-label="Search Testdata descriptors"></label>'
      + '<button type="button" aria-label="Copy Testdata value">Copy</button>'
      + '<button type="button">Preview first 50 generated records</button>';
    document.body.append(section);

    applyUiLocale('zh-Hant');

    const headings = section.querySelectorAll('h2');
    expect(headings[0]?.textContent).toBe('檔案目錄');
    expect(headings[1]?.textContent).toBe('描述項');
    expect(section.querySelector('label')?.textContent).toBe('篩選檔案');
    const filter = section.querySelector('input');
    expect(filter?.getAttribute('aria-label')).toBe('路徑、資源或動作');
    expect(filter?.getAttribute('placeholder')).toBe('路徑、資源或動作');
    expect(section.querySelectorAll('p')[0]?.textContent).toBe('唯讀存取');
    expect(section.querySelectorAll('p')[1]?.textContent).toBe('唯讀檢視 Package 描述項與記錄。');
    expect(section.querySelectorAll('input')[1]?.getAttribute('aria-label')).toBe('搜尋 Testdata 描述項');
    expect(section.querySelector('button[aria-label="複製 Testdata 值"]')?.textContent).toBe('複製');
    expect(section.querySelectorAll('button')[1]?.textContent).toBe('預覽前 50 筆產生的記錄');

    applyUiLocale('en');
    expect(headings[0]?.textContent).toBe('File catalog');
    expect(section.querySelector('button[aria-label="Copy Testdata value"]')?.textContent).toBe('Copy');
  });
});
