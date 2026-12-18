(function () {
  'use strict';

  var wave = document.querySelector('.p-wave');
  if (wave) {
    var count = Math.max(32, Math.floor(wave.clientWidth / 8));
    for (var i = 0; i < count; i++) {
      var bar = document.createElement('span');
      var height = 22 + 78 * Math.abs(Math.sin(i * 0.47) * Math.cos(i * 0.13 + 1));
      bar.style.height = height.toFixed(1) + '%';
      bar.style.animationDelay = ((i % 14) * 0.13).toFixed(2) + 's';
      if (i < count * 0.42) bar.className = 'on';
      wave.appendChild(bar);
    }
  }

  function openGuide(hash) {
    var target;
    try {
      target = document.getElementById(decodeURIComponent(hash.replace(/^#/, '')));
    } catch (error) {
      return;
    }
    if (target && target.matches('details.guide-item')) target.open = true;
  }

  document.querySelectorAll('a[href^="#"]').forEach(function (link) {
    link.addEventListener('click', function () { openGuide(link.hash); });
  });
  window.addEventListener('hashchange', function () { openGuide(window.location.hash); });
  openGuide(window.location.hash);

  document.querySelectorAll('.copy-btn').forEach(function (button) {
    button.addEventListener('click', function () {
      var source = document.getElementById(button.getAttribute('data-copy'));
      if (!source) return;
      var text = source.textContent.trim();
      function finish(success) {
        button.textContent = success ? '已复制' : '请手动复制';
        button.classList.toggle('ok', success);
        setTimeout(function () {
          button.textContent = '复制';
          button.classList.remove('ok');
        }, 1800);
      }
      function fallback() {
        var input = document.createElement('textarea');
        input.value = text;
        input.style.position = 'fixed';
        input.style.left = '-9999px';
        document.body.appendChild(input);
        input.select();
        var copied = false;
        try { copied = document.execCommand('copy'); } catch (error) { /* Show manual copy feedback. */ }
        input.remove();
        button.focus({ preventScroll: true });
        finish(copied);
      }
      if (navigator.clipboard && window.isSecureContext) {
        navigator.clipboard.writeText(text).then(function () { finish(true); }, fallback);
      } else {
        fallback();
      }
    });
  });

  // The 5.2 guide and the version of the published Android APK are independent.
  fetch('https://api.github.com/repos/kxdebug/Timbre/releases?per_page=100')
    .then(function (response) {
      if (!response.ok) throw new Error(response.status);
      return response.json();
    })
    .then(function (releases) {
      if (!Array.isArray(releases)) return;
      var latestAndroid = null;
      var total = 0;
      releases.forEach(function (release) {
        if (release.draft) return;
        var assets = Array.isArray(release.assets) ? release.assets : [];
        assets.forEach(function (asset) {
          if (/\.(apk|ipa)$/i.test(asset.name) && Number.isFinite(asset.download_count) && asset.download_count > 0) {
            total += asset.download_count;
          }
        });
        if (latestAndroid || release.prerelease || typeof release.tag_name !== 'string') return;
        var apk = assets.find(function (asset) {
          return /\.apk$/i.test(asset.name) && /^https:\/\/github\.com\/kxdebug\/Timbre\/releases\/download\//.test(asset.browser_download_url);
        });
        if (apk) latestAndroid = { version: 'v' + release.tag_name.replace(/^v/i, ''), url: apk.browser_download_url };
      });
      if (latestAndroid) {
        document.querySelectorAll('.js-ver').forEach(function (element) {
          element.textContent = latestAndroid.version;
          element.hidden = false;
        });
        document.querySelectorAll('.js-apk').forEach(function (element) { element.href = latestAndroid.url; });
        document.querySelectorAll('.js-published').forEach(function (element) {
          element.textContent = '当前 Android 已发布：' + latestAndroid.version + '，功能以该版本发布说明为准。';
        });
      }
      if (total > 0) {
        document.querySelector('.js-dl-n').textContent = total.toLocaleString('zh-CN');
        document.querySelector('.js-dl').hidden = false;
      }
    })
    .catch(function () { /* The Releases links remain usable without the API. */ });
})();
