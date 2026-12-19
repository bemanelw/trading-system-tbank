'use strict';
const byId = id => document.getElementById(id);
const fmt = new Intl.NumberFormat('ru-RU', {maximumFractionDigits:2});
const msk = new Intl.DateTimeFormat('ru-RU', {timeZone:'Europe/Moscow',hour:'2-digit',minute:'2-digit',second:'2-digit'});
const day = value => value.slice(0,10).split('-').reverse().join('.');
const notice = byId('explanation');
let stale, compositionTimer;
let stocks = [], sortKey = 'weight', ascending = false;

function fillRow(ticker, direction, size, price) {
    const row=byId('plan').insertRow();
    for(const text of [ticker,direction,size,price]) row.insertCell().textContent=text;
    row.cells[1].className=direction==='Покупка'?'buy':'sell';
}

function render(status) {
    clearTimeout(stale);
    const {state,effective,symbols=[],message,link,published,checked,quote,priced}=status;
    byId('decision').dataset.state=state;
    byId('checked').textContent=checked ? 'Проверено '+msk.format(checked)+' МСК' : '';
    byId('event-date').textContent=effective ? 'Пересмотр '+day(effective) : 'Решение Мосбиржи';
    byId('outcome').textContent=({
        UNCHANGED:'Новых включений нет',
        IDLE:'Ближайший пересмотр ещё не объявлен',
        REVIEW:'Проверьте публикацию',
        ERROR:'Проверка недоступна',
        OFFLINE:'Мониторинг отключён'
    })[state] || (symbols.length ? symbols.join(' · ') : message);
    const source=byId('release');
    source.parentElement.hidden=!link;
    if(link) {
        source.href=link;
        byId('published').textContent='Опубликовано '+day(published)+' в '+published.slice(11,16)+' МСК';
    }
    const notes={
        UNCHANGED:'Сигнала на вход нет. Скринер продолжает следить за объявлениями.',
        IDLE:'Проверяем новости биржи каждые 5 минут.',
        OFFLINE:'Доступен архив пересмотров.',
        PLAN:'Новые участники индекса'
    };
    notice.textContent=notes[state] || (byId('outcome').textContent!==message ? message : '');
    notice.hidden=!notice.textContent;
    byId('positions').hidden=true;
    byId('plan').replaceChildren();
    if(state==='OFFLINE') {
        source.parentElement.hidden=false;
        source.href='/history.html';
        source.target='_self';
        source.textContent='Открыть историю';
        return;
    }
    if (!quote) return;
    const remaining=priced+15000-Date.now();
    const expired=()=>render({...status,quote:null,state:'WAITING',message:'Обновляем котировки'});
    if (remaining<=0) return expired();
    stale=setTimeout(expired,remaining);
    const {plan,contract,bid}=quote;
    if(state!=='PLAN' || !plan.contracts) return;
    for(const h of plan.holdings) fillRow(h.ticker,'Покупка',fmt.format(h.quantity)+' шт.',fmt.format(h.price)+' ₽');
    fillRow(contract,'Продажа',plan.contracts+' контр.',fmt.format(bid)+' п.');
    byId('positions').hidden=false;
    byId('priced').textContent='Стаканы на '+msk.format(priced)+' МСК';
    byId('quality').textContent='Сумма по акциям '+fmt.format(plan.nominal)+' ₽ · '+plan.reason;
}

function renderWeights() {
    const term=byId('find').value.trim().toLowerCase();
    const filtered=stocks.filter(s=>(s.ticker+' '+s.name).toLowerCase().includes(term));
    filtered.sort((a,b)=>{
        const diff=sortKey==='weight' ? a.weight-b.weight : a[sortKey].localeCompare(b[sortKey],'ru');
        return (ascending?diff:-diff) || a.ticker.localeCompare(b.ticker);
    });
    const body=byId('constituents');
    body.replaceChildren();
    const max=Math.max(1,...stocks.map(s=>s.weight));
    for (const stock of filtered) {
        const row=body.insertRow();
        row.insertCell().textContent=stock.ticker;
        row.insertCell().textContent=stock.name;
        const cell=row.insertCell();
        const bar=document.createElement('meter');
        bar.max=max;
        bar.value=stock.weight;
        bar.setAttribute('aria-hidden','true');
        cell.append(bar,document.createTextNode(fmt.format(stock.weight)+'%'));
    }
    if(stocks.length) byId('list-state').textContent=filtered.length?'':'Совпадений нет';
}
byId('find').oninput=renderWeights;
for(const button of document.querySelectorAll('button[data-key]')) {
    button.onclick=()=>{
        const key=button.dataset.key;
        ascending=sortKey===key ? !ascending : key!=='weight';
        sortKey=key;
        for(const cell of document.querySelectorAll('th[aria-sort]')) cell.removeAttribute('aria-sort');
        button.parentElement.setAttribute('aria-sort',ascending?'ascending':'descending');
        renderWeights();
    };
}

async function get(path,timeout=6000) {
    const r=await fetch('/api/rebalance/'+path,{signal:AbortSignal.timeout(timeout)});
    if(!r.ok) throw new Error();
    return r.json();
}

async function composition() {
    byId('members').hidden=false;
    let delay=900000;
    try {
        const data=await get('composition',18000);
        stocks=data.stocks.map(s=>({...s,weight:Number(s.weight)}));
        const form=new Intl.PluralRules('ru').select(stocks.length);
        const noun={one:'бумага',few:'бумаги',many:'бумаг'}[form];
        byId('asof').textContent=stocks.length+' '+noun+' на '+day(data.date);
        renderWeights();
    } catch {
        byId('list-state').textContent=stocks.length?'Не удалось обновить состав. Показаны последние данные.':'Состав индекса временно недоступен.';
        delay=60000;
    }
    compositionTimer=setTimeout(composition,delay);
}

async function refresh() {
    let delay=5000;
    try {
        const data=await get('monitor');
        render(data);
        if(data.state==='OFFLINE') return;
        if(!compositionTimer) {
            compositionTimer=-1;
            composition();
        }
        if(data.state==='LOADING') delay=1500;
    } catch {
        render({state:'ERROR',message:'Нет связи со скринером. Повторяем подключение.'});
    }
    setTimeout(refresh,delay);
}
refresh();
