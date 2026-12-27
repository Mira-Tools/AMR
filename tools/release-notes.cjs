const fs = require('node:fs');

const version = process.argv[2];
const repo = process.env.GITHUB_REPOSITORY || 'Mira-Tools/AMR';
const languages = { en: 'English', zh: '简体中文', 'zh-Hant': '繁體中文' };

function history(language) {
  const file = 'docs/updates/' + language + '.md';
  const sections = fs.readFileSync(file, 'utf8').split(/^## v/m).slice(1).map(section => {
    const [number, ...lines] = section.trim().split(/\r?\n/);
    const notes = lines.filter(line => line.trim());
    if (!/^\d+\.\d+\.\d+$/.test(number) || !notes.length || notes.some(line => !/^- \*\*[^*]+\*\* \S/.test(line))) {
      throw Error('Invalid update in ' + file + ' for v' + number);
    }
    return { number, notes };
  });
  if (sections.length !== 5 || sections[0].number !== version) {
    throw Error(file + ' must list the five most recent versions starting with v' + version);
  }
  return sections;
}

const [english, chinese, traditional] = Object.keys(languages).map(history);
for (const other of [chinese, traditional]) {
  if (english.some(({ number, notes }, i) => number !== other[i].number || notes.length !== other[i].notes.length)) {
    throw Error('Versions and change counts must match across docs/updates');
  }
}
const links = Object.entries(languages).map(([code, label]) =>
  '[' + label + '](https://github.com/' + repo + '/blob/v' + version + '/docs/updates/' + code + '.md)');
console.log([english[0].notes.join('\n'), '---', chinese[0].notes.join('\n'), links.join(' · ')].join('\n\n'));
