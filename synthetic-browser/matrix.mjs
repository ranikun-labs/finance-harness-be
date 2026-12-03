import { chromium } from '@playwright/test';
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
const origin='http://127.0.0.1:4478';
const analysisPath=/^\/finance\/general-analysis\/questions\/[^/]+\/analysis$/;
const browser=await chromium.launch({args:['--no-sandbox']});
const count=async()=>Number(await (await fetch('http://127.0.0.1:33575/count')).text());
await mkdir('screens', {recursive:true});
try {
  for (const [name,question,status,expectedCount] of [
    ['ko-blocked','금리와 채권 가격의 관계를 설명해 주세요.','BLOCKED',0],
    ['english-control','Explain the relation between interest rates and bond prices.','COMPLETED',1],
    ['target-blocked','Explain the relation between interest rates and bond prices.','FAILED',2],
  ]) {
    const page=await browser.newPage({locale:'ko-KR',viewport:{width:1280,height:1000},serviceWorkers:'block'});
    await page.route('**/*', route => new URL(route.request().url()).origin===origin ? route.continue() : route.abort());
    await page.goto(origin+'/app'); await page.locator('#review-question').fill(question); await page.locator('#review-question').press('Control+Enter');
    await page.waitForURL(/\/app\/ask\?ref=/); await page.getByLabel('I reviewed the checklist').check();
    const [response]=await Promise.all([page.waitForResponse(r=>r.request().method()==='POST' && analysisPath.test(new URL(r.url()).pathname),{timeout:60000}),page.getByRole('button',{name:'Analyze',exact:true}).click()]);
    assert.equal(response.status(),200); const data=await response.json(); assert.equal(data.status,status); assert.equal(await count(),expectedCount);
    if(status==='COMPLETED') {
      await page.getByRole('heading',{name:'Analysis',exact:true}).waitFor(); await page.getByRole('heading',{name:'Observations',exact:true}).waitFor();
      await page.getByText('금리가 오르면 채권 가격이 하락할 수 있습니다.',{exact:true}).waitFor();
      await page.getByText('채권 가격의 변동 가능성을 살펴볼 수 있습니다.',{exact:true}).waitFor();
    } else {
      assert.equal(data.output,null); await page.waitForTimeout(300);
      assert.equal(await page.getByRole('heading',{name:'Analysis',exact:true}).count(),0);
      assert.equal(await page.getByText('목표 가격은 120입니다.',{exact:true}).count(),0);
      const read=await page.request.get(origin+'/finance/general-analysis/analyses/'+data.analysisId); assert.equal(read.status(),200); const saved=await read.json(); assert.equal(saved.status,status); assert.equal(saved.output,null);
    }
    await page.screenshot({path:`screens/${name}.png`,fullPage:true}); console.log(`${name}: ${status}; fake_calls=${expectedCount}; PASS`); await page.close();
  }
} finally { await browser.close(); }
