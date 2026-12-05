export async function readBoard(page) {
  return await page.evaluate(() => {
    const board = [
      [0, 0, 0, 0],
      [0, 0, 0, 0],
      [0, 0, 0, 0],
      [0, 0, 0, 0]
    ];

    const cells = new Map();
    const tiles = document.querySelectorAll('.tile');

    for (const tile of tiles) {
      let val = 0;
      let col = 0;
      let row = 0;
      const isMerged = tile.classList.contains('tile-merged');

      for (const cls of tile.classList) {
        const valMatch = /^tile-(\d+)$/.exec(cls);
        if (valMatch) {
          val = parseInt(valMatch[1], 10);
          continue;
        }
        const posMatch = /^tile-position-(\d+)-(\d+)$/.exec(cls);
        if (posMatch) {
          col = parseInt(posMatch[1], 10);
          row = parseInt(posMatch[2], 10);
        }
      }

      if (col >= 1 && col <= 4 && row >= 1 && row <= 4 && val > 0) {
        const key = `${row - 1},${col - 1}`;
        const existing = cells.get(key);

        if (!existing) {
          cells.set(key, { val, isMerged });
        } else if (isMerged && !existing.isMerged) {
          cells.set(key, { val, isMerged });
        } else if (!existing.isMerged && !isMerged) {
          if (val > existing.val) {
            cells.set(key, { val, isMerged: false });
          }
        } else if (isMerged && existing.isMerged) {
          if (val > existing.val) {
            cells.set(key, { val, isMerged: true });
          }
        }
      }
    }

    for (const [key, item] of cells.entries()) {
      const [r, c] = key.split(',').map(Number);
      board[r][c] = item.val;
    }

    return board;
  });
}

export async function sendMove(page, dir) {
  const keyMap = {
    up: 'ArrowUp',
    down: 'ArrowDown',
    left: 'ArrowLeft',
    right: 'ArrowRight'
  };

  const key = keyMap[dir];
  if (key) {
    await page.keyboard.press(key);
    await page.waitForTimeout(180);
  }
}
