'use strict';
function displayTradingStatus(status) {
    const target=document.getElementById('execution-mode');
    const modes={PAPER:'Только просмотр',SANDBOX:'Песочница',LIVE:'Реальный счёт'};
    const label=modes[status?.mode];
    const parts=[label || 'Режим неизвестен'];
    if(status?.unresolved) parts.push('Нужна сверка');
    else if(status?.hasPosition || status?.position) parts.push('Пара открыта');
    if(status?.armed) parts.push('Заявки разрешены');
    else if(label && status.mode!=='PAPER' && !status.position && !status.hasPosition && !status.unresolved) parts.push('Наблюдение');
    const text=parts.join(' · ');
    if(target.textContent!==text) target.textContent=text;
    target.classList.toggle('attention',status?.mode==='LIVE' || !!status?.armed || !!status?.unresolved);
    target.title=status?.mode==='PAPER' ? 'Отправка заявок брокеру отключена' : 'Управление парной торговлей';
}

// The pairs page gets the same status from its order stream.
if(!document.getElementById('toggle-execution')) {
    async function checkTrading() {
        try {
            const response=await fetch('/api/trading/status',{signal:AbortSignal.timeout(5000)});
            displayTradingStatus(response.ok ? await response.json() : null);
        } catch { displayTradingStatus(null); }
        setTimeout(checkTrading,5000);
    }
    checkTrading();
}
