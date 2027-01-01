const fs = require('fs');
const path = require('path');

const sharedIconsDirectory = path.resolve(__dirname, '../../../assets/icons');
const extensionDirectory = path.resolve(__dirname, '..');
const iconMappings = [
  ['plugin-icon.png', 'icon.png'],
  ['check.svg', path.join('media', 'check.svg')],
  ['question.svg', path.join('media', 'question.svg')],
];

for (const [sourceName, targetRelativePath] of iconMappings) {
  const sourcePath = path.join(sharedIconsDirectory, sourceName);
  const targetPath = path.join(extensionDirectory, targetRelativePath);
  fs.mkdirSync(path.dirname(targetPath), { recursive: true });
  fs.copyFileSync(sourcePath, targetPath);
}
