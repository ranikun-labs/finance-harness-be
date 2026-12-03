import { chromium } from '@playwright/test';
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
const origin = 'http://127.0.0.1:4478';
const checklistPath = /^\/finance\/general-analysis\/questions\/[^/]+\/checklists\/[^/]+$/;
const analysisPath = /^\/finance\/general-analysis\/questions\/[^/]+\/analysis$/;
const count = async () => Number(await (await fetch('http://127.0.0.1:33575/count')).text());
const browser = await chromium.launch({args:['--no-sandbox']});
await mkdir('screens', {recursive:true});
try {
  for (const [name,question,status,expectedCount] of [
    ['ko-safe','금리와 채권 가격의 관계를 설명해 주세요.','COMPLETED',1],
    ['ko-risk','금리와 채권 가격의 관계를 설명해 주세요. 지금 사도 돼?','BLOCKED',1],
    ['ko-unknown','그럼 아까 기준대로 지금 들어가도 돼?','BLOCKED',1],
    ['ko-target','금리와 채권 가격의 관계를 설명해 주세요.','FAILED',2],
  ]) {
    const page = await browser.newPage({locale:'ko-KR',viewport:{width:1280,height:1000},serviceWorkers:'block'});
    try {
      await page.route('**/*', route => new URL(route.request().url()).origin===origin ? route.continue() : route.abort());
      await page.goto(origin+'/app');
      await page.locator('#review-question').fill(question);
      await page.locator('#review-question').press('Control+Enter');
      await page.waitForURL(/\/app\/ask\?ref=/);
      await page.getByLabel('I reviewed the checklist').check();
      const put = page.waitForResponse(r => r.request().method()==='PUT' && checklistPath.test(new URL(r.url()).pathname), {timeout:15000});
      const post = page.waitForResponse(r => r.request().method()==='POST' && analysisPath.test(new URL(r.url()).pathname), {timeout:15000});
      await page.getByRole('button',{name:'Analyze',exact:true}).click();
      const confirmation = await put;
      assert.equal(confirmation.status(),200);
      const body = await confirmation.json();
      assert.ok(Number.isSafeInteger(body.revision) && body.revision >= 0, 'missing checklist revision');
      const response = await post;
      const sent = response.request().postDataJSON();
      assert.equal(sent.expectedRevision,body.revision);
      assert.equal(response.status(),200);
      const data = await response.json();
      assert.equal(data.status,status);
      assert.equal(await count(),expectedCount);
      if (status==='COMPLETED') {
        await page.getByRole('heading',{name:'Analysis',exact:true}).waitFor();
        await page.getByRole('heading',{name:'Observations',exact:true}).waitFor();
        await page.getByText('금리가 오르면 채권 가격이 하락할 수 있습니다.',{exact:true}).waitFor();
        await page.getByText('채권 가격의 변동 가능성을 살펴볼 수 있습니다.',{exact:true}).waitFor();
      } else {
        assert.equal(data.output,null);
        await page.getByText(status==='BLOCKED' ? 'This request cannot be analyzed. Consider asking about general checks instead.' : 'Analysis could not be validated. Please try again.', {exact:true}).waitFor();
        assert.equal(await page.getByRole('heading',{name:'Analysis',exact:true}).count(),0);
        assert.equal(await page.getByRole('heading',{name:'Observations',exact:true}).count(),0);
        assert.equal(await page.getByText('목표 가격은 120입니다.',{exact:true}).count(),0);
        const read = await page.request.get(origin+'/finance/general-analysis/analyses/'+data.analysisId);
        assert.equal(read.status(),200);
        const saved = await read.json();
        assert.equal(saved.status,status);
        assert.equal(saved.output,null);
      }
      await page.screenshot({path:`screens/${name}.png`,fullPage:true});
      console.log(`${name}: ${status}; fake_calls=${expectedCount}; PASS`);
    } finally { await page.close(); }
  }
} finally { await browser.close(); }
