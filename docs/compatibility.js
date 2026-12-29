const filters = document.querySelector('form[role="search"]');
const query = document.getElementById('query');
const brand = document.getElementById('brand');
const statusFilter = document.getElementById('status');
const reset = document.getElementById('reset');
const phones = document.getElementById('phones');
const results = document.querySelector('.toolbar h2');
const fa = document.documentElement.lang === 'fa';

function normalize(value) {
  return value.toLowerCase()
    .replace(/[۰-۹٠-٩]/g, digit => digit.charCodeAt(0) % 16)
    .replace(/ي/g, 'ی').replace(/ك/g, 'ک')
    .replace(/[^\p{L}\p{N}+]/gu, '');
}

const aliases = {
  Samsung: 'سامسونگ گلکسی', Xiaomi: 'شیائومی', POCO: 'پوکو', Redmi: 'ردمی',
  Google: 'گوگل پیکسل', Motorola: 'موتورولا موتو', Nothing: 'ناتینگ فون'
};
const entries = Array.from(phones.querySelectorAll('details'), row => {
  const model = row.querySelector('.model');
  const builds = Array.from(row.querySelectorAll('.evidence bdi'), el => el.textContent);
  const keys = [model.firstChild.textContent, model.lastChild.textContent, aliases[row.dataset.brand], ...builds];
  return { row, keys: keys.map(normalize) };
});

function filterPhones() {
  const terms = query.value.trim().split(/\s+/).map(normalize);
  let count = 0;
  for (const { row, keys } of entries) {
    row.hidden = (brand.value && row.dataset.brand !== brand.value) ||
      (statusFilter.value && row.dataset.status !== statusFilter.value) ||
      !terms.every(term => keys.some(key => key.includes(term)));
    if (!row.hidden) count++;
  }
  results.textContent = fa ? count.toLocaleString('fa-IR') + ' مدل گوشی' : count + (count === 1 ? ' phone' : ' phones');
  phones.hidden = count === 0;
  document.getElementById('empty').hidden = count !== 0;
  reset.hidden = !query.value && !brand.value && !statusFilter.value;
}

filters.addEventListener('input', filterPhones);
filters.addEventListener('submit', event => event.preventDefault());
reset.addEventListener('click', () => {
  filters.reset();
  filterPhones();
  query.focus();
});
filters.hidden = false;
filterPhones();
