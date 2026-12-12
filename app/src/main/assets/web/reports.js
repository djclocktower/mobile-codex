/* No networking here: consent refers to an immutable native snapshot. */
(function(root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory;
  else root.MobileCodexReports = factory;
})(typeof window === 'object' ? window : globalThis, function(options) {
  'use strict';
  const {document, call, t, show, close} = options;
  const $ = id => document.getElementById(id);
  let reportId = '', sending = false, epoch = 0, availabilityRevision = 0, cancelling = null;
  const status = text => { $('report-status').textContent = text; };
  function controls() { $('report-send').disabled = sending || !reportId; $('report-send').textContent = t(sending ? 'Sending…' : 'Send to public GitHub'); }
  function launchers(available) {
    for (const id of ['report-open', 'report-login-open', 'report-error-open']) $(id).hidden = !available;
  }
  function clearPreview() {
    ++epoch; reportId = '';
    $('report-payload').textContent = '';
    controls();
  }
  function available(value) {
    ++availabilityRevision;
    const active = value === true || value?.available === true;
    launchers(active);
    if (!active || value?.previewInvalidated === true) {
      clearPreview();
      $('report-result').hidden = true;
      delete $('report-result').dataset.url;
      if (!sending) status(t(active ? 'The error report changed. Reopen it to review the current report.' : 'No error report is available yet. Open this after an error occurs.'));
    }
  }
  async function refresh() {
    const revision = availabilityRevision;
    try {
      const value = await call('reports.status');
      if (revision === availabilityRevision) available(value);
    } catch { /* Keep launchers hidden until native availability is known. */ }
  }
  launchers(false);
  controls();
  async function open() {
    if (cancelling) await cancelling;
    if (sending) { show('report-dialog'); return; }
    const generation = ++epoch; reportId = ''; controls();
    $('report-payload').textContent = ''; $('report-result').hidden = true;
    status(t('Preparing error report.')); show('report-dialog');
    try {
      const value = await call('reports.preview'); if (generation !== epoch) return;
      if (value.status !== 'preview') { if (value.status === 'unavailable') available(false); status(t('No error report is available yet. Open this after an error occurs.')); return; }
      reportId = value.reportId;
      $('report-payload').textContent = JSON.stringify(value.payload, null, 2);
      status(''); controls();
    } catch { if (generation === epoch) status(t('Could not prepare the report. Please open it again.')); }
  }
  async function send() {
    if (sending || !reportId) return;
    sending = true; const revision = availabilityRevision; controls();
    status(t('Sending. A report already posted may remain even if you cancel.'));
    try {
      const value = await call('reports.send', {reportId, consent:true});
      if (value.status === 'sent' && /^https:\/\/github\.com\/nokryong\/mobile-codex\/issues\/[1-9][0-9]*$/.test(value.url)) {
        $('report-result').dataset.url = value.url; $('report-result').hidden = false;
        status(t(value.grouped ? 'Grouped with an existing issue for the same error.' : 'Error report posted to GitHub.'));
        clearPreview();
        if (revision === availabilityRevision) launchers(false);
      } else status(t(value.status === 'cancelled' ? 'Sending cancelled. Reopen the error report to review it before retrying.' : 'Could not confirm submission. Check your connection and retry. The same report will not be posted twice.'));
    } catch { status(t('Could not confirm submission. Check your connection and retry. The same report will not be posted twice.')); }
    finally { sending = false; controls(); }
  }
  async function cancel() {
    if (cancelling) return cancelling;
    clearPreview();
    if (sending) status(t('Cancelling…'));
    else close('report-dialog');
    // Reopening waits for native revocation, so an older cancel cannot erase
    // a newly requested consent snapshot. The report itself remains retryable.
    cancelling = call('reports.cancel').catch(() => {});
    try { await cancelling; } finally { cancelling = null; }
  }
  $('report-send').addEventListener('click', send);
  $('report-open').addEventListener('click', open);
  $('report-login-open').addEventListener('click', open);
  $('report-error-open').addEventListener('click', open);
  $('report-result').addEventListener('click', () => call('ui.externalBrowser', {url:$('report-result').dataset.url}).catch(() => status(t('Could not open the link. Please try again.'))));
  return {open, send, cancel, available, refresh, isSending:() => sending};
});
