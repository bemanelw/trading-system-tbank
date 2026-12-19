'use strict';
const byId = id => document.getElementById(id);
const show = (id, value) => byId(id).textContent = value;
const rub = new Intl.NumberFormat('ru-RU', {minimumFractionDigits:2, maximumFractionDigits:2});
const number = n => rub.format(n);
const date = d => d.slice(0,10).split('-').reverse().join('.');
const time = d => date(d) + d.slice(10);
let replay, pos = 0, timer, request = 0, allEvents = [];
async function api(url, opts) {
    const response = await fetch('/api/rebalance/' + url, opts);
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Запрос не выполнен');
    return data;
}
function pause() {
    clearTimeout(timer);
    timer = null;
    show('play', pos && pos < replay.frames.length-1 ? 'Продолжить' : 'Воспроизвести');
}
function schedule() {
    clearTimeout(timer);
    show('play','Пауза');
    timer = setTimeout(() => {
        pos++;
        render();
        if (pos < replay.frames.length-1) schedule();
        else pause();
    }, 4000 / Number(byId('speed').value));
}
const signed = value => (value > 0 ? '+' : '') + number(value).replace('-', '−');
const money = value => signed(value) + ' ₽';
const shortDate = value => date(value).slice(0,5);

function chart() {
    if (!replay || !byId('chart').clientWidth) return;
    const canvas=byId('chart');
    const w=canvas.clientWidth, h=canvas.clientHeight, ratio=window.devicePixelRatio || 1;
    canvas.width=w*ratio;
    canvas.height=h*ratio;
    const c=canvas.getContext('2d');
    c.scale(ratio,ratio);
    const {frames,event,plan}=replay;
    const rows=frames.slice(2,pos+1);
    const theme=getComputedStyle(canvas);
    const colorOf=name=>theme.getPropertyValue('--'+name).trim();
    c.font='14px "Segoe UI",sans-serif';
    if (rows.length<2) {
        const milestones=[
            [event.published,'Биржа объявила включение'],
            [event.entry,'Покупка акций и продажа фьючерса'],
            [event.exit,'Закрытие позиции'],
            [event.effective,'Новый состав IMOEX']
        ];
        canvas.setAttribute('aria-label',plan.contracts ? milestones.map(([d,t])=>date(d)+' '+t).join('. ') : plan.reason);
        c.textBaseline='middle';
        if(!plan.contracts) {
            c.fillStyle=colorOf('text');
            c.fillText(plan.reason,4,h/2,w-8);
            return;
        }
        milestones.forEach(([d,label],i)=>{
            const y=(i+.5)*h/4;
            c.fillStyle=(i===Number(pos>0))?colorOf('accent'):colorOf('muted');
            c.fillText(shortDate(d),4,y);
            c.fillText(label,64,y,w-68);
        });
        return;
    }
    const last=rows.at(-1);
    canvas.setAttribute('aria-label', 'Изменение цен с покупки. Акции '+signed(last.basketPct)+'%, индекс '+signed(last.indexPct)+'%.');
    const values=rows.flatMap(f=>[f.basketPct,f.indexPct]);
    const lo=Math.floor(Math.min(0,...values)), hi=Math.ceil(Math.max(1,...values));
    const stride=Math.max(1,Math.ceil((hi-lo)/5));
    const x=i=>5+(w-62)*i/Math.max(1,frames.length-3);
    const y=v=>14+(h-44)*(hi-v)/(hi-lo);
    c.font='13px "Segoe UI",sans-serif';
    c.textAlign='right';
    for(let v=Math.ceil(lo/stride)*stride;v<=hi;v+=stride){
        c.fillStyle=colorOf('muted');
        c.fillText(v+'%',w-3,y(v)+4);
        c.strokeStyle=v===0?colorOf('edge'):colorOf('line');
        c.setLineDash(v===0?[]:[3,3]);
        c.beginPath();c.moveTo(5,y(v));c.lineTo(w-48,y(v));c.stroke();
    }
    c.fillStyle=colorOf('muted');
    const ticks=w<460?3:5;
    for(let i=0;i<ticks;i++){
        const point=Math.round((frames.length-3)*i/(ticks-1));
        c.textAlign=i===0?'left':'center';
        c.fillText(shortDate(frames[point+2].time),x(point),h-5);
    }
    for (const [field,color,dash] of [['indexPct',colorOf('index'),[6,4]],['basketPct',colorOf('accent'),[]]]) {
        c.strokeStyle=color;c.fillStyle=color;c.lineWidth=dash.length?2:2.5;
        c.setLineDash(dash);c.lineJoin='round';
        c.beginPath();
        rows.forEach((f,i)=>c.lineTo(x(i),y(f[field])));
        c.stroke();c.beginPath();
        c.arc(x(rows.length-1),y(last[field]),3.5,0,Math.PI*2);c.fill();
    }
}

function render() {
    const {frames,plan,event}=replay, f=frames[pos];
    const skip=!plan.contracts, closed=!skip && pos===frames.length-1;
    byId('seek').value=pos;
    byId('seek').setAttribute('aria-valuetext',time(f.time)+' '+f.stage);
    byId('step').disabled=skip || closed;
    byId('play').disabled=skip;
    show('phase',skip?'Вход пропущен':f.stage);
    show('stamp',time(f.time)+(f.time.includes('итог')?'':' МСК'));
    byId('rating').hidden=pos<2;
    show('grade',plan.grade);
    show('participation',number(plan.participation*100)+'%');
    show('mismatch',number(plan.mismatch*100)+'%');
    byId('reason').hidden=!skip;
    show('reason',skip?plan.reason:'');
    show('progress',(pos+1)+' / '+frames.length);
    for(const [id,value] of Object.entries({total:f.pnl,stock:f.stock,hedge:f.hedge,fees:f.fees,div:f.dividends})) {
        const active=pos>0 && (id!=='hedge'||pos>=2);
        show(id,active ? (id==='fees'?number(value)+' ₽':money(value)) : '—');
        byId(id).className=active && value && id!=='fees' ? (value>0?'gain':'loss') : '';
    }
    byId('divRow').hidden=!f.dividends;
    byId('fund').hidden=pos<3;
    show('fund','За тот же срок резерв в 320 тыс. ₽ в LQDT (ранее VTBM) дал бы '+money(f.fundGain)+' до расходов.');
    show('ret',pos>=2?signed(f.basketPct)+'%':'');
    show('idx',pos>=2?signed(f.indexPct)+'%':'');
    show('spread',pos>=2?'Разница '+signed(f.basketPct-f.indexPct)+' п. п.':'');
    const body=byId('fills');
    body.replaceChildren();
    for(const frame of frames.slice(0,pos+1)) {
        for(const fill of frame.fills) {
            const row=body.insertRow(), future=fill.ticker===event.contract;
            const units=fill.units+(future?' контр.':' шт.');
            const price=number(fill.price)+(future?' п.':' ₽');
            for(const v of [time(frame.time),fill.ticker,fill.side,units,price,number(fill.commission)+' ₽'])
                row.insertCell().textContent=v;
            row.cells[2].className=fill.side==='Продажа'?'loss':'gain';
            row.cells[4].title=fill.price.toLocaleString('ru-RU',{maximumFractionDigits:6});
        }
    }
    if (!body.rows.length) {
        const cell=body.insertRow().insertCell();
        cell.colSpan=6;cell.textContent=skip?'Сделок нет':'Ожидаем открытия позиции';
    }
    chart();
}

async function load() {
    const version=++request;
    pause();replay=null;pos=0;
    byId('error').hidden=true;
    byId('workspace').hidden=true;
    byId('loading').hidden=false;
    byId('source').removeAttribute('href');

    try {
        const params=new URLSearchParams({effective:byId('events').value,budget:byId('budget').value,tariff:byId('tariff').value});
        const data=await api('replay?'+params);
        if(version!==request)return;
        replay=data;
        const {event,frames}=data;
        pos=frames.length-1;
        byId('source').href=event.link;
        show('start',date(event.published));show('end',date(event.exit));
        show('dates','Объявление '+date(event.published)+' · Включение '+date(event.effective));
        show('pair',event.tickers.join(' + '));
        const label=document.createElement('span');
        label.textContent=' / '+event.contract;
        byId('pair').append(label);
        show('basketName',event.tickers.length===1?event.tickers[0]:'Акции');
        show('futureName','Фьючерс '+event.contract);
        byId('seek').max=frames.length-1;
        byId('seek').disabled=frames.length<=1;
        byId('reset').disabled=frames.length<=1;
        byId('loading').hidden=true;
        byId('workspace').hidden=false;
        render();pause();
    } catch(e) {if(version===request)fail(e);}
}
function fail(e) {byId('loading').hidden=true;byId('error').hidden=false;show('error',e.message);}
byId('play').onclick=()=>{
    if(timer){pause();return;}
    if(!replay || replay.frames.length<2)return;
    if(pos===replay.frames.length-1){pos=0;render();}
    schedule();
};
function seek(i){if(!replay)return;pos=Math.min(i,replay.frames.length-1);pause();render();}
byId('step').onclick=()=>seek(pos+1);
byId('reset').onclick=()=>seek(0);
byId('seek').oninput=e=>seek(Number(e.target.value));
byId('speed').onchange=()=>{if(timer)schedule();};
new ResizeObserver(chart).observe(byId('chart'));

function historyUrl(date) {
    const params=new URLSearchParams();
    if(date) params.set('date',date);
    if(byId('budget').value!=='200000') params.set('budget',byId('budget').value);
    if(byId('tariff').value!=='TRADER') params.set('tariff',byId('tariff').value);
    return '/history.html'+(params.size?'?'+params:'');
}

function displaySelection() {
    const effective=byId('events').value;
    byId('back').href=historyUrl();
    byId('history').hidden=!!effective;
    byId('selection').hidden=byId('back').hidden=!effective;
    byId('error').hidden=true;
    const budget=Number(byId('budget').value).toLocaleString('ru-RU');
    show('settings-summary',budget+' ₽ · '+byId('tariff').selectedOptions[0].textContent);
    history.replaceState(null,'',historyUrl(effective));
    if(effective) return load();
    request++;
    byId('loading').hidden=true;
    return refreshHistory();
}

async function refreshHistory() {
    const version=request, body=byId('archive');
    body.replaceChildren();
    show('summary','Считаем сделки…');
    try {
        const results=await Promise.all(allEvents.map(e=>api('replay?'+new URLSearchParams({
            effective:e.effective,budget:byId('budget').value,tariff:byId('tariff').value
        }))));
        if(version!==request)return;
        let total=0, count=0;
        for(const r of results) {
            const row=body.insertRow(), link=document.createElement('a');
            link.textContent=date(r.event.effective);
            link.href=historyUrl(r.event.effective);
            link.setAttribute('aria-label','Открыть пересмотр '+date(r.event.effective)+' '+r.event.tickers.join(', '));
            row.insertCell().append(link);
            row.insertCell().textContent=r.event.tickers.join(' + ');
            row.insertCell().textContent=r.plan.grade;
            const last=r.frames.at(-1);
            if(r.plan.contracts){total+=last.pnl;count++;}
            for(const val of [last.stock,last.hedge,last.pnl]){
                const td=row.insertCell();
                td.textContent=r.plan.contracts?number(val):'—';
                td.className=val>0?'gain':val<0?'loss':'';
            }
        }
        show('summary','Сделок '+count+' из '+results.length+' · результат '+number(total)+' ₽ до налога и операций с фондом');
    }catch(error){if(version===request)show('summary',error.message);}
}
api('events').then(events=>{
    if(!events.length) throw new Error('В архиве нет пересмотров');
    allEvents=events;
    for(const e of events)byId('events').add(new Option(date(e.effective)+' · '+e.tickers.join(' + '),e.effective));
    const query=new URLSearchParams(location.search);
    for(const key of ['budget','tariff','events']){
        const el=byId(key);
        const value=query.get(key==='events'?'date':key);
        if(key==='events'||Array.from(el.options).some(option=>option.value===value)) el.value=value || '';
        el.onchange=displaySelection;
    }
    return displaySelection();
}).catch(fail);
