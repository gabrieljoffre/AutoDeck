// Animação de abertura (~2,8 s, ou até ~9 s esperando as conexões) e animação do logo no topo ao tocar

import { el, createHondaEmblemSvg } from './util.js';

let currentBrand = 'HONDA';
let introDone = false;
let introStarted = false;
let introTimers = [];
let replayTimers = [];

function clearTimers(list) {
  while (list.length) clearTimeout(list.pop());
}

function renderBrandBadge(node, brandText, width = 48, height = 39) {
  if (!node) return;
  const clean = String(brandText || 'HONDA').trim().toUpperCase();
  if (clean === 'HONDA') {
    node.replaceChildren(createHondaEmblemSvg(width, height, 'currentColor'));
  } else {
    node.textContent = clean.charAt(0) || 'H';
  }
}

function populateLetters(container, brandText, initiallyShown = false) {
  container.replaceChildren();
  const chars = String(brandText || 'HONDA').split('');
  const spans = chars.map((ch) => {
    const sp = el('span', { className: initiallyShown ? 'brand-char shown' : 'brand-char' }, ch === ' ' ? '\u00A0' : ch);
    container.appendChild(sp);
    return sp;
  });
  return spans;
}

export function initIntro() {
  const topBtn = document.getElementById('top-logo-btn');
  const topEmblem = document.getElementById('top-emblem');
  const topLetters = document.getElementById('top-brand-letters');
  const introEmblem = document.getElementById('intro-emblem');

  renderBrandBadge(topEmblem, currentBrand, 46, 38);
  renderBrandBadge(introEmblem, currentBrand, 56, 46);
  populateLetters(topLetters, currentBrand, true);

  topBtn.addEventListener('click', () => {
    replayTopLogo();
  });

  // Inicia a abertura após breve janela (90ms) para dar chance ao estado inicial informar introMode=="VIDEO"
  const bootTimer = setTimeout(() => {
    if (!introDone && !introStarted) {
      runFullIntro();
    }
  }, 90);
  introTimers.push(bootTimer);
}

export function skipIntroImmediately() {
  if (introDone) return;
  introDone = true;
  introStarted = true;
  clearTimers(introTimers);
  holdRelease = null;
  showIntroStatus(false);

  const overlay = document.getElementById('intro-overlay');
  const appShell = document.getElementById('app-shell');
  const topEmblem = document.getElementById('top-emblem');
  const topLetters = document.getElementById('top-brand-letters');

  overlay.classList.add('hidden');
  appShell.classList.remove('app-hidden');
  topEmblem.style.transform = 'translateX(0px) scale(1)';
  topEmblem.style.opacity = '1';
  populateLetters(topLetters, currentBrand, true);
}

export function updateBrandAndIntroMode(brand, introMode) {
  const nextBrand = String(brand || 'HONDA').trim() || 'HONDA';
  if (nextBrand !== currentBrand) {
    currentBrand = nextBrand;
    renderBrandBadge(document.getElementById('top-emblem'), currentBrand, 46, 38);
    renderBrandBadge(document.getElementById('intro-emblem'), currentBrand, 56, 46);
    populateLetters(document.getElementById('top-brand-letters'), currentBrand, true);
  }

  if (String(introMode || '').toUpperCase() === 'VIDEO' && !introDone) {
    skipIntroImmediately();
  }
}

export function runFullIntro() {
  const overlay = document.getElementById('intro-overlay');
  const stage = document.getElementById('intro-stage');
  const emblem = document.getElementById('intro-emblem');
  const lettersWrap = document.getElementById('intro-letters');
  const appShell = document.getElementById('app-shell');
  const topBtn = document.getElementById('top-logo-btn');

  clearTimers(introTimers);
  introStarted = true;
  introDone = false;
  holdRelease = null;
  showIntroStatus(false);

  overlay.classList.remove('hidden', 'intro-fade-bg');
  appShell.classList.add('app-hidden');

  renderBrandBadge(emblem, currentBrand, 56, 46);
  emblem.classList.remove('visible');
  lettersWrap.classList.remove('expanded');
  const letterSpans = populateLetters(lettersWrap, currentBrand, false);

  stage.style.transition = 'none';
  stage.style.transform = 'translate(0px, 0px) scale(1.75)';
  stage.style.opacity = '1';
  void stage.offsetWidth;
  stage.style.transition = 'transform 0.72s cubic-bezier(0.22, 0.85, 0.24, 1), opacity 0.35s ease';

  // 1) Emblema Honda surge e cresce no centro
  introTimers.push(setTimeout(() => {
    emblem.classList.add('visible');
  }, 80));

  // 2) Letras H O N D A aparecem uma a uma
  introTimers.push(setTimeout(() => {
    lettersWrap.classList.add('expanded');
  }, 640));

  letterSpans.forEach((sp, idx) => {
    introTimers.push(setTimeout(() => {
      sp.classList.add('shown');
    }, 720 + idx * 105));
  });

  // 3) Logo fica no centro enquanto internet do celular, OBD e Spotify conectam
  //    (no máximo HOLD_MAX_MS; toque na tela pula). Se já estiver tudo pronto, segue direto.
  const slideAt = 720 + letterSpans.length * 105 + 380;
  const startedAt = Date.now();
  introTimers.push(setTimeout(() => {
    if (startupSettled()) {
      finishIntro();
      return;
    }
    showIntroStatus(true);
    holdRelease = finishIntro;
    overlay.addEventListener('click', releaseHold, { once: true });
    introTimers.push(setTimeout(releaseHold, Math.max(0, HOLD_MAX_MS - (Date.now() - startedAt))));
  }, slideAt));

  // 4) Conjunto desliza até o logo do topo e o painel surge com fade
  function finishIntro() {
    holdRelease = null;
    showIntroStatus(false);
    const rect = topBtn.getBoundingClientRect();
    const cx = window.innerWidth / 2;
    const cy = window.innerHeight / 2;
    const tx = rect.width > 0 ? (rect.left + rect.width / 2 - cx) : 0;
    const ty = rect.height > 0 ? (rect.top + rect.height / 2 - cy) : -(cy - 44);
    stage.style.transform = `translate(${tx.toFixed(1)}px, ${ty.toFixed(1)}px) scale(1)`;

    introTimers.push(setTimeout(() => {
      appShell.classList.remove('app-hidden');
      overlay.classList.add('intro-fade-bg');
    }, 480));

    introTimers.push(setTimeout(() => {
      stage.style.opacity = '0';
    }, 680));

    introTimers.push(setTimeout(() => {
      overlay.classList.add('hidden');
      introDone = true;
    }, 1180));
  }
}

// ---------------------------------------------------------------------------
// Conexões durante a abertura
// ---------------------------------------------------------------------------

const HOLD_MAX_MS = 9000;
let startupInfo = null;
let holdRelease = null;

function releaseHold() {
  const fn = holdRelease;
  holdRelease = null;
  if (fn) fn();
}

function startupSettled() {
  // Sem estado ainda (ponte não respondeu) conta como pendente
  return Boolean(startupInfo) && !startupInfo.active;
}

function showIntroStatus(visible) {
  document.getElementById('intro-status')?.classList.toggle('visible', visible);
  document.getElementById('intro-skip')?.classList.toggle('visible', visible);
}

function renderIntroStatus() {
  const list = document.getElementById('intro-status');
  if (!list) return;
  const items = Array.isArray(startupInfo?.items) ? startupInfo.items : [];
  list.replaceChildren(...items.map((it) => {
    const state = String(it.state || 'wait');
    const label = state === 'warn' && it.key === 'net' ? 'Celular sem dados' : String(it.label || '');
    return el('li', { className: state }, [el('span', { className: 'intro-dot' }), label]);
  }));
}

/** Recebe o status de inicialização (Internet, OBD-II, Spotify) a cada atualização de estado. */
export function updateIntroStartup(startup) {
  startupInfo = startup || null;
  renderIntroStatus();
  if (holdRelease && startupSettled()) releaseHold();
}

export function replayTopLogo() {
  clearTimers(replayTimers);
  const topEmblem = document.getElementById('top-emblem');
  const topLetters = document.getElementById('top-brand-letters');
  const spans = populateLetters(topLetters, currentBrand, false);
  const logoOff = Math.round((12 + currentBrand.length * 20) / 2);

  topEmblem.style.transition = 'none';
  topEmblem.style.opacity = '0';
  topEmblem.style.transform = `translateX(${logoOff}px) scale(0.5)`;
  void topEmblem.offsetWidth;
  topEmblem.style.transition = 'transform 0.75s cubic-bezier(0.2, 0.8, 0.2, 1), opacity 0.45s ease';

  replayTimers.push(setTimeout(() => {
    topEmblem.style.opacity = '1';
    topEmblem.style.transform = `translateX(${logoOff}px) scale(1.15)`;
  }, 80));

  replayTimers.push(setTimeout(() => {
    topEmblem.style.transform = 'translateX(0px) scale(1)';
  }, 820));

  spans.forEach((sp, i) => {
    replayTimers.push(setTimeout(() => {
      sp.classList.add('shown');
    }, 1020 + i * 90));
  });
}
