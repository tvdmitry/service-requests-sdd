async (page) => {
  const { address, id } = {"address": "127.0.0.1:59146", "id": "cdbaa563-d4df-40ac-acd6-b704fe5d0d0c", "resultId": "40bbd15a-b103-4f32-aef8-0217c9aef06f"};
  const logout = page.getByRole('button', { name: 'Выйти' });
  const login = page.getByLabel('Логин');
  await page.goto('http://' + address + '/requests/' + id);
  await logout.or(login).waitFor();
  if (await logout.isVisible()) await logout.click();
  await login.fill('requester');
  await page.getByLabel('Пароль').fill('Demo-T02-2026!');
  await page.getByRole('button', { name: 'Войти', exact: true }).click();
  const attention = page.getByText('Требует внимания', { exact: true });
  const late = page.getByText('Просрочена', { exact: true });
  const accept = page.getByRole('button', { name: 'Принять результат', exact: true });
  const facts = page.locator('.request-facts').first();
  await attention.waitFor();
  await late.waitFor();
  await accept.waitFor();
  await page.getByText('T10 verified result', { exact: true }).first().waitFor();
  const visible = await facts.innerText();
  if (!['На приёмке','Ответственный','Следующий шаг','Запрошенный срок'].every(label => visible.includes(label))) throw new Error(visible);
  const layouts = [];
  for (const width of [320, 390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    const layout = await page.evaluate(() => [document.documentElement.clientWidth, document.documentElement.scrollWidth]);
    if (layout[0] !== layout[1]) throw new Error(JSON.stringify(layout));
    layouts.push(layout);
  }
  await accept.focus();
  await page.keyboard.press('Enter');
  await facts.getByText('Принята', { exact: true }).waitFor();
  await attention.waitFor({ state: 'hidden' });
  return { cardFacts: 'PASS', openLateAfter24h: 'PASS', explicitAcceptance: 'PASS', viewportWidths: layouts };
}
