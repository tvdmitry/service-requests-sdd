async (page) => {
  const results = [];
  const width = async (label, viewport) => {
    await page.setViewportSize({ width: viewport, height: 900 });
    const result = await page.evaluate(() => ({
      viewport: document.documentElement.clientWidth,
      content: document.documentElement.scrollWidth,
      overflowing: [...document.querySelectorAll('input, select, button')].filter(el => el.getBoundingClientRect().right > document.documentElement.clientWidth).map(el => el.id || el.getAttribute('type') || el.tagName),
    }));
    results.push({ label, viewport, ...result });
  };
  const signIn = async (username) => {
    await page.getByLabel('Логин').fill(username);
    await page.getByLabel('Пароль').fill('Demo-T02-2026!');
    await page.getByRole('button', { name: 'Войти', exact: true }).click();
  };
  await page.goto('http://127.0.0.1:59146');
  const logout = page.getByRole('button', { name: 'Выйти' });
  await logout.or(page.getByLabel('Логин')).waitFor();
  if (await logout.isVisible()) { await logout.click(); await page.reload(); }
  await page.getByLabel('Логин').waitFor();
  await width('login', 320);
  await page.keyboard.press('Tab');
  if (await page.getByRole('button', { name: 'Проверить снова' }).evaluate(el => el === document.activeElement)) await page.keyboard.press('Tab');
  if (!(await page.getByLabel('Логин').evaluate(el => el === document.activeElement))) throw new Error('Keyboard could not reach username');
  await page.keyboard.type('requester');
  await page.keyboard.press('Tab');
  if (!(await page.getByLabel('Пароль').evaluate(el => el === document.activeElement))) throw new Error('Keyboard could not reach password');
  await page.keyboard.type('Demo-T02-2026!');
  await page.keyboard.press('Enter');
  await page.getByRole('link', { name: 'Создать заявку' }).click();
  await page.getByLabel('Услуга', { exact: true }).selectOption('IT_SUPPORT');
  await width('IT create', 320);
  await width('IT create', 390);
  await width('IT create', 768);
  await width('IT create', 1440);
  await page.getByLabel('Услуга', { exact: true }).selectOption('TRANSPORT');
  await width('Transport create', 320);
  await page.getByRole('button', { name: 'Отправить заявку' }).focus();
  await page.keyboard.press('Enter');
  const invalid = await page.evaluate(() => ({ active: document.activeElement.id, invalid: document.activeElement.getAttribute('aria-invalid'), described: document.activeElement.getAttribute('aria-describedby'), error: document.getElementById(document.activeElement.getAttribute('aria-describedby'))?.textContent }));
  if (invalid.invalid !== 'true' || !invalid.error) throw new Error('Validation focus or error binding missing');
  results.push({ keyboard: 'PASS', invalid });
  await page.getByRole('button', { name: 'Выйти' }).click();
  await signIn('org.manager');
  await page.getByRole('link', { name: 'Сводка' }).click();
  await page.getByText('Время среза', { exact: true }).waitFor();
  await width('Overview', 320);
  await width('Overview', 390);
  await width('Overview', 768);
  await width('Overview', 1440);
  return results;
}
