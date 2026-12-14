const slider = document.querySelector('#buffer');
const bufferValue = document.querySelector('#buffer-value');
const bufferHint = document.querySelector('#buffer-hint');

function updatePreview() {
  const value = slider.valueAsNumber;
  const min = Number(slider.min);
  const max = Number(slider.max);
  const progress = (value - min) / (max - min) * 100;

  slider.style.setProperty('--progress', `${progress}%`);
  slider.setAttribute('aria-valuetext', `${value} milliseconds`);
  bufferValue.textContent = `${value} ms`;

  if (value < 150) {
    bufferHint.textContent = 'Less delay for games and video on a stable network.';
  } else if (value === 300) {
    bufferHint.textContent = '300 ms is the app’s default for everyday listening.';
  } else if (value <= 325) {
    bufferHint.textContent = 'A middle setting for everyday listening.';
  } else {
    bufferHint.textContent = 'More time to recover from Wi-Fi stalls, with extra delay.';
  }
}

slider.addEventListener('input', updatePreview);
updatePreview();
