"use strict";

const byId = (id) => document.getElementById(id);
const prices = new Intl.NumberFormat("ru-RU", {maximumFractionDigits: 6});
const integers = new Intl.NumberFormat("ru-RU");
const scores = new Intl.NumberFormat("ru-RU", {maximumFractionDigits: 2});
const rubles = new Intl.NumberFormat("ru-RU", {style: "currency", currency: "RUB"});
const moneyValues = new Intl.NumberFormat("ru-RU", {minimumFractionDigits: 2, maximumFractionDigits: 6});
const reportTime = new Intl.DateTimeFormat("ru-RU", {
    day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit",
});
const contractDate = new Intl.DateTimeFormat("ru-RU", {day: "2-digit", month: "2-digit", timeZone: "Europe/Moscow"});
const clock = new Intl.DateTimeFormat("ru-RU", {
    hour: "2-digit", minute: "2-digit", second: "2-digit", fractionalSecondDigits: 3,
});
const phases = {
    STOPPED: ["Стаканы отключены", ""],
    STARTING: ["Подготовка", "pending"],
    CONNECTING: ["Подключение к брокеру", "pending"],
    LIVE: ["Поток подключён", "live"],
    RECONNECTING: ["Переподключение", "pending"],
    STOPPING: ["Остановка", "pending"],
    FAILED: ["Нет данных", "failed"],
};
const tradingStatuses = {
    NORMAL_TRADING: "Торги", NOT_AVAILABLE_FOR_TRADING: "Торговля недоступна",
    OPENING_AUCTION: "Аукцион открытия", CLOSING_AUCTION: "Аукцион закрытия",
    BREAK_IN_TRADING: "Перерыв", DEALER_NORMAL_TRADING: "Дилерский режим",
};
const orderStatuses = {
    AWAITING_CONFIRMATION: "Сверка", WORKING: "В работе", FILLED: "Исполнена",
    CANCELLED: "Отменена", REJECTED: "Отклонена",
};
const positionPhases = {OPENING: "Вход", OPEN: "Открыта", CLOSING: "Выход"};
let view;
let feed;
let selected = "";
let busy = false;
let connectedToPanel = false;
let executionDataKey = "";

function escapeHtml(value) {
    return String(value ?? "").replace(/[&<>"']/g, (char) => ({
        "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
    })[char]);
}

const price = (value) => value == null ? "—" : prices.format(value);
const time = (value) => value ? clock.format(new Date(value)) : "—";
const status = (value) => value ? tradingStatuses[value] ?? value : "—";
const money = (value) => value == null ? "—" : moneyValues.format(value);
const amountClass = (value) => value > 0 ? "gain" : value < 0 ? "loss" : "";

function connection(label, indicator) {
    byId("connection-label").textContent = label;
    byId("connection-dot").className = "dot " + indicator;
}

let marketConfigured = null;
async function checkMarketConfiguration() {
    try {
        const response = await fetch("/api/capture/configured", {signal: AbortSignal.timeout(5000)});
        marketConfigured = response.ok ? await response.json() : null;
    } catch {
        marketConfigured = null;
    }
    if (view) render(view);
}

function updateControls() {
    const blocked = busy || !connectedToPanel || !view;
    const trading = view?.execution;
    const available = ["SANDBOX","LIVE"].includes(trading?.mode);
    const canEnter = available && (!view?.stockFutures || trading.mode === "SANDBOX");
    const active = !!view?.active;
    const capture = byId("toggle-capture");
    if (!busy) capture.checked = active;
    capture.disabled = blocked || (active ? view.phase === "STOPPING" || !!trading?.position
        : marketConfigured === false || !view.configured.length);
    const execution = byId("toggle-execution");
    if (!busy) execution.checked = !!trading?.armed;
    byId("order-help").textContent = !canEnter ? "Заявки по акциям и фьючерсам доступны только в песочнице."
        : trading?.unresolved ? "Сначала сверьте позицию с брокером."
        : view.phase !== "LIVE" && !trading?.armed ? "Сначала подключите поток стаканов."
        : "Бот откроет позицию при сигнале. После отключения он продолжит следить за выходом из открытой позиции.";
    byId("order-label").textContent = trading?.mode === "LIVE" ? "Заявки на реальном счёте" : "Заявки в песочнице";
    execution.disabled = blocked || !available ||
        (!trading.armed && (!canEnter || trading.unresolved || view.phase !== "LIVE" || view.instruments.length < 2));
    const canChoose = !blocked && !active && !trading?.position && !trading?.armed;
    byId("choose-instruments").disabled = blocked;
    byId("instrument-first").disabled = !canChoose;
    byId("instrument-second").disabled = !canChoose;
    byId("instrument-mode").disabled = !canChoose;
    byId("future-stocks").disabled = !canChoose;
    byId("save-instruments").disabled = !canChoose;
    byId("cancel-instruments").disabled = busy;
    byId("instrument-help").textContent = trading?.position
        ? "Сменить инструменты можно после закрытия позиции."
        : active || trading?.armed ? "Чтобы сменить инструменты, остановите стаканы и автоторговлю."
            : byId("instrument-mode").value === "futures"
                ? "Введите тикеры через запятую. Терминал подберёт ближайший подходящий контракт для каждого."
                : "Выберите из списка или введите два тикера TQBR.";
    byId("close-execution").disabled = blocked || !available || !trading.position;
    byId("confirm-flat").disabled = blocked || !available || !trading.position || trading.unresolved;
}

function render(data) {
    view = data;
    connection(...(phases[data.phase] ?? ["Неизвестно", "pending"]));
    byId("connection-note").textContent = !data.active && marketConfigured === false
        ? "Для стаканов добавьте TINVEST_READ_ONLY_TOKEN в .env и обновите страницу."
        : !data.active && data.phase === "STOPPED" ? "" : data.active && data.execution?.position
        ? "Стаканы нужны для закрытия открытой позиции." : data.note;
    byId("pair").textContent = data.stockFutures ? "Акции и фьючерсы" : data.configured.slice(0, 2).join(" / ") || "Парная торговля";
    byId("pair-quotes").textContent = data.stockFutures ? (data.active ? "Для первого расчёта нужно 60 наблюдений. Нажмите на пару, чтобы посмотреть расчёт." : data.configured.join(" · ")) : data.phase === "LIVE" ? data.instruments.slice(0, 2).map((instrument) =>
        instrument.ticker + "  " + price(instrument.bid) + " / " + price(instrument.ask)).join("    ·    ") : "";
    byId("market-flow").textContent = data.active && data.messages
        ? "Последнее обновление " + time(data.lastReceivedAt) : "";
    byId("market-summary").textContent = data.messages ? integers.format(data.messages) + " сообщ." : "";
    byId("session-path").textContent = data.session ? "market-data/" + data.session : "—";
    if (byId("market-details").open) {
        renderMarket(data.instruments, data.selected);
    }
    for (const id of ["score-block", "chart-area", "signal-message"]) byId(id).hidden = data.stockFutures;
    byId("stock-futures").hidden = !data.stockFutures;
    const broker = ["SANDBOX","LIVE"].includes(data.execution?.mode);
    document.querySelector(".signal-head").hidden = data.stockFutures;
    byId("execution-details").hidden = !broker;
    byId("broker-control").hidden = !broker;
    if (data.stockFutures) renderStockFutures(data.stockFutureSignals ?? []);
    else {
        byId("pair-inspector").close();
        renderSignal(data.paper, data.phase);
    }
    renderExecution(data.execution);
    updateControls();
}

let focusedPair;
const rounded = new Intl.NumberFormat("ru-RU", {minimumFractionDigits: 2, maximumFractionDigits: 2});
const signed = new Intl.NumberFormat("ru-RU", {minimumFractionDigits: 2, maximumFractionDigits: 2, signDisplay: "exceptZero"});
const amount = value => value == null ? "—" : rounded.format(value);

function renderStockFutures(rows) {
    const body = byId("stock-futures-rows");
    byId("stock-futures-empty").hidden = rows.length > 0;
    byId("stock-futures-empty").textContent = view.active ? "Ожидаем данные по выбранным связкам."
        : "Запустите стаканы, чтобы увидеть связки.";
    const signals = rows.filter(row => row.signal).length;
    byId("scan-summary").textContent = rows.length
        ? "Пар в списке " + rows.length + "  ·  " + (signals ? "Сигналов сейчас " + signals : "Сигналов пока нет")
        : "Нет активных пар";
    byId("limit-note").textContent = rows.length
        ? "Лимит " + rubles.format(rows[0].legLimitRub) + " действует отдельно на стоимость акций и номинал фьючерса. Сигнал не означает, что брокер исполнил заявку."
        : "";
    if (!rows.length) {
        byId("pair-inspector").close();
        body.replaceChildren();
        return;
    }
    const quotes = new Map(view.instruments.map(i => [i.ticker, i]));
    const active = rows.find(row => row.future === focusedPair)
        ?? rows.find(row => row.stock === view.selected?.ticker || row.future === view.selected?.ticker)
        ?? rows[0];
    const byStock = new Map(rows.map(row => [row.stock, row]));
    // Keep click targets in the configured order even when the best opportunity changes.
    const ordered = view.configured.map(ticker => byStock.get(ticker)).filter(Boolean);
    const list = ordered.length === rows.length ? ordered : [...rows];
    const sort = byId("sort-pairs").value;
    if (sort === "stock") list.sort((a,b) => a.stock.localeCompare(b.stock));
    if (sort === "gap") list.sort((a,b) => gap(a) - gap(b));
    const focus = body.contains(document.activeElement) ? document.activeElement.closest("tr")?.dataset.future : null;
    if (body.rows.length !== list.length || list.some((r,i) => body.rows[i].dataset.future !== r.future)) {
        body.replaceChildren();
        for (const row of list) {
            const tr = body.insertRow();
            tr.dataset.future = row.future;
            const button = document.createElement("button");
            button.type = "button";
            button.className = "ticker";
            button.append(row.stock, Object.assign(document.createElement("span"), {textContent: " / " + row.future}));
            button.setAttribute("aria-haspopup", "dialog");
            button.addEventListener("click", () => {
                focusedPair = row.future;
                renderStockFutures(view.stockFutureSignals);
                renderEstimate(view.stockFutureSignals.find(item => item.future === focusedPair));
                byId("pair-inspector").showModal();
                const stock = view.instruments.find(i => i.ticker === row.stock);
                if (stock && stock.uid !== selected) {
                    selected = stock.uid;
                    subscribe();
                }
            });
            tr.insertCell().append(button);
            tr.addEventListener("click", event => {
                if (!button.contains(event.target)) button.click();
            });
            if (focus === row.future) button.focus({preventScroll:true});
            for (let i=0; i<7; i++) tr.insertCell();
            const progress = document.createElement("progress");
            progress.setAttribute("aria-label", "Наблюдения для первого расчёта");
            tr.cells[6].append(progress, document.createElement("span"));
        }
    }
    list.forEach((row, i) => {
        const tr = body.rows[i], cells = tr.cells, calc = row.lastEstimate;
        tr.classList.toggle("qualified", row.signal);
        cells[1].textContent = price(quotes.get(row.stock)?.ask);
        cells[2].textContent = price(quotes.get(row.future)?.bid);
        cells[3].textContent = row.fresh ? amount(calc?.entryBasisRub) : "—";
        cells[4].textContent = row.fresh && calc?.targetRub != null ? amount(threshold(calc)) : "—";
        const [progress, label] = cells[6].children;
        const warming = row.samples < row.warmup;
        progress.max = row.warmup;
        progress.value = Math.min(row.samples, row.warmup);
        label.textContent = warming ? row.samples + " / " + row.warmup : "Готово";
        const missing = gap(row);
        cells[5].textContent = !Number.isFinite(missing) ? "—"
            : missing <= 0 ? "Достигнут" : missing < 0.005 ? "< 0,01" : amount(missing);
        cells[5].title = "Порог минус базис на один контракт";
        cells[7].textContent = reason(row);
        cells[7].className = row.signal ? "gain" : "muted";
    });
    if (byId("pair-inspector").open) renderEstimate(active);
}

function threshold(calc) {
    return calc.targetRub + calc.feesRub + calc.minimumRub;
}

function gap(row) {
    const calc = row.lastEstimate;
    return row.fresh && calc?.limitNetRub != null ? calc.minimumRub - calc.limitNetRub : Infinity;
}

function reason(row) {
    if (row.signal) return "Есть сигнал";
    if (row.status.startsWith("Устарел стакан ")) return "Ждём обновления " + row.status.split(" ").pop();
    if (row.status.startsWith("Ждём корректные цены ")) return "Проверяем цены " + row.status.split(" ").pop();
    if (row.status === "Сбор данных") return "Собираем историю";
    if (row.status === "Ниже порога") return "Разница мала";
    if (row.status.includes("лимит")) return "Сумма выше лимита";
    return row.status;
}

byId("sort-pairs").addEventListener("change", () => {
    if (view?.stockFutures) renderStockFutures(view.stockFutureSignals ?? []);
});

function renderEstimate(row) {
    const calc = row.lastEstimate;
    byId("calc-pair").textContent = row.stock + " / " + row.future + " · " + row.shares + " акций на контракт";
    byId("calc-time").textContent = calc ? (row.fresh ? "Расчёт " : "Последний расчёт ") + time(calc.time) : "";
    byId("calc-size").textContent = calc ? "Акции " + rubles.format(calc.stockRub)
        + " · Фьючерс " + rubles.format(calc.futureRub) + " · Акции и обеспечение " + rubles.format(calc.capitalRub) : "";
    const lines = byId("calculation");
    const values = calc ? [
        ["Базис входа", calc.entryBasisRub],
        ["Средний базис закрытия", calc.targetRub],
        ["Комиссии за четыре операции", calc.feesRub],
        ["Минимальный запас", calc.minimumRub],
        ["Порог входа", calc.targetRub != null ? threshold(calc) : null],
    ] : [];
    lines.innerHTML = values.map(([name,value]) => "<dt>" + name + "</dt><dd>" + (value == null ? "—" : rubles.format(value)) + "</dd>").join("");
    const expression = byId("calc-equation");
    expression.textContent = "";
    if (calc?.targetRub != null) {
        const term = value => value < 0 ? "(" + amount(value) + ")" : amount(value);
        expression.textContent = "Базис " + term(calc.entryBasisRub) + " − ориентир " + term(calc.targetRub)
            + " − комиссии " + amount(calc.feesRub) + " = " + signed.format(calc.limitNetRub)
            + " ₽ при возврате к среднему";
    }
    const decision = byId("calc-decision");
    decision.className = row.signal ? "gain" : "";
    if (!row.fresh) decision.textContent = row.status + ". Вход заблокирован." +
        (row.samples < row.warmup ? " Собрано " + row.samples + " из " + row.warmup + " наблюдений." : "");
    else if (calc.requiredLimitRub > row.legLimitRub) decision.textContent = "Для одной стороны нужно " +
        rubles.format(calc.requiredLimitRub) + " при лимите " + rubles.format(row.legLimitRub);
    else if (calc.targetRub == null) decision.textContent = "Собрано " + row.samples + " из " + row.warmup + " наблюдений. После прогрева ждём новую котировку.";
    else if (row.signal) decision.textContent = "Сигнал · купить " + row.shares + " " + row.stock + " и продать 1 " + row.future
        + ". Уровень сигнала — " + row.grade.toLowerCase() + ".";
    else if (calc.limitNetRub < calc.minimumRub) decision.textContent = "До порога входа не хватает " + rubles.format(calc.minimumRub - calc.limitNetRub);
    else decision.textContent = row.status;
}



function renderExecution(execution) {
    const mode = execution?.mode ?? "PAPER";
    displayTradingStatus(execution);
    const position = execution?.position;
    byId("execution-message").textContent = view.stockFutures && mode !== "SANDBOX" ? "Эта стратегия доступна только в песочнице."
        : mode === "PAPER" ? "Отправка заявок отключена."
        : !execution.armed && position?.phase === "OPEN" && !execution.unresolved
            ? "Новые входы выключены. Выход по открытой паре автоматический."
            : (execution.message ?? "").replaceAll("SANDBOX","Песочница").replaceAll("LIVE","Реальный счёт");
    byId("execution-message").hidden = !execution?.armed && !execution?.position && !execution?.unresolved;
    const entry = execution?.entryStats;
    byId("entry-diagnostics").hidden = mode === "PAPER" || view.stockFutures || !entry;
    if (entry) {
        byId("entry-checked").textContent = integers.format(entry.checked);
        byId("entry-threshold").textContent = integers.format(entry.aboveThreshold);
        byId("entry-cost-blocks").textContent = integers.format(entry.blockedByCosts);
        const lastCandidate = byId("entry-last-candidate");
        lastCandidate.hidden = !entry.lastCandidate;
        lastCandidate.textContent = (entry.lastCandidate ?? "") +
            (entry.expectedGross == null || entry.costs == null ? "" :
                " · движение " + rubles.format(entry.expectedGross) + " · издержки " + rubles.format(entry.costs));
    }
    byId("execution-position").textContent = position
        ? positionPhases[position.phase] + " · " + position.longTicker + " " + position.longLots +
          " / " + position.shortTicker + " " + position.shortLots + " лотов"
        : "Нет открытой брокерской пары";
    const recovery = byId("position-recovery");
    recovery.hidden = !position;
    if (!position) recovery.open = false;

    const report = execution?.report;
    const orders = execution?.orders ?? [];
    const dataKey = JSON.stringify([mode, report, orders]);
    if (executionDataKey === dataKey) return;
    executionDataKey = dataKey;
    const pairs = report?.pairs ?? [];
    const pricedCount = report?.pricedCount ?? 0;
    const net = byId("broker-net");
    net.textContent = report?.net == null ? "—" : rubles.format(report.net);
    net.title = report?.net == null ? "" : money(report.net) + " ₽";
    net.className = amountClass(report?.net);
    byId("broker-report-scope").textContent = "Последние 20 закрытых пар по этому счёту" +
        (pricedCount < pairs.length ? " · в итог включены пары с полными данными об исполнении" : "");
    byId("closed-pairs").innerHTML = pairs.map((pair) => {
        const label = escapeHtml(pair.longTicker) + " / " + escapeHtml(pair.shortTicker);
        const net = pair.net == null ? '<span class="muted">Нет данных</span>' : money(pair.net);
        return `<tr><td>${reportTime.format(new Date(pair.openedAt))}</td><td class="instrument-name">${label}</td>
            <td>${money(pair.bought)}</td><td>${money(pair.sold)}</td><td class="${amountClass(pair.gross)}">${money(pair.gross)}</td>
            <td>${money(pair.commission)}</td><td class="net-result ${amountClass(pair.net)}">${net}</td></tr>`;
    }).join("");
    byId("closed-pairs-empty").hidden = pairs.length > 0;

    byId("broker-orders").innerHTML = orders.map((order) => {
        const buy = order.side === "BUY";
        const statusLabel = escapeHtml(orderStatuses[order.status] ?? order.status);
        const statusClass = order.status === "FILLED" ? "filled" : order.status === "REJECTED" ? "rejected" : "";
        return `<tr title="${escapeHtml(order.brokerId ?? order.id)}">
            <td>${reportTime.format(new Date(order.time))}</td><td class="instrument-name">${escapeHtml(order.ticker)}</td>
            <td class="${buy ? "buy" : "sell"}">${buy ? "Покупка" : "Продажа"}</td><td>${order.entry ? "Вход" : "Выход"}</td>
            <td>${price(order.limit)}${order.future ? " пт." : " ₽/шт."}</td>
            <td class="actual-price">${price(order.averagePrice)}${order.averagePrice == null ? "" : order.future ? " ₽/контр." : " ₽/шт."}</td>
            <td>${integers.format(order.filled)} / ${integers.format(order.lots)}</td>
            <td>${money(order.executedValue)}</td><td>${money(order.commission)}</td>
            <td><span class="order-status ${statusClass}">${statusLabel}</span></td></tr>`;
    }).join("");
    byId("broker-orders-empty").hidden = orders.length > 0;
}

function renderMarket(instruments, details) {
    const watchlist = byId("watchlist");
    const activeTicker = document.activeElement?.dataset?.uid;
    watchlist.innerHTML = instruments.map((row) => {
        const current = row.uid === details?.uid;
        const age = row.ageMs == null ? "—" : integers.format(row.ageMs) + " мс";
        return '<tr class="' + (current ? "selected" : "") + '"><td><button type="button" class="ticker" data-uid="' +
            escapeHtml(row.uid) + '" aria-pressed="' + current + '">' + escapeHtml(row.ticker) +
            "<small>" + escapeHtml(status(row.status)) + "</small></button></td><td class='buy'>" + price(row.bid) +
            "</td><td class='sell'>" + price(row.ask) + "</td><td>" + age + "</td></tr>";
    }).join("");
    if (activeTicker) {
        [...watchlist.querySelectorAll("button")].find((button) => button.dataset.uid === activeTicker)
            ?.focus({preventScroll: true});
    }
    byId("watchlist-empty").hidden = instruments.length > 0;
    byId("book-ticker").textContent = details?.ticker ?? "";
    byId("book-quality").textContent = details?.consistent == null
        ? "Ожидание котировок" : details.consistent ? "Согласованный" : "Неполный снимок";
    byId("book-exchange").textContent = time(details?.exchangeTime);
    byId("book-received").textContent = time(details?.receivedAt);
    const row = instruments.find((entry) => entry.uid === details?.uid);
    byId("book-status").textContent = status(row?.status);
    byId("trade-count").textContent = row ? integers.format(row.trades) : "—";

    const levels = (name, entries) => {
        byId(name).innerHTML = (entries ?? []).map((level) =>
            "<tr><td>" + price(level.price) + "</td><td>" + integers.format(level.lots) + "</td></tr>").join("");
    };
    levels("bids", details?.bids);
    levels("asks", details?.asks);

    const prints = details?.trades ?? [];
    byId("trades").innerHTML = prints.map((trade) => {
        const buy = trade.direction === "BUY";
        const sell = trade.direction === "SELL";
        return "<tr><td>" + time(trade.exchangeTime) + "</td><td>" + price(trade.price) +
            "</td><td>" + integers.format(trade.lots) + '</td><td class="' + (buy ? "buy" : sell ? "sell" : "") +
            '">' + (buy ? "Покупка" : sell ? "Продажа" : "—") + "</td></tr>";
    }).join("");
    byId("trades-empty").hidden = prints.length > 0;
}

function renderSignal(paper, phase) {
    const currentScore = phase === "LIVE" ? paper?.score : null;
    byId("score").textContent = currentScore == null ? "—" : scores.format(currentScore);
    const pair = view.configured;
    byId("signal-message").textContent = Math.abs(currentScore) >= 2 && pair.length >= 2
        ? (currentScore < 0 ? "Лонг " + pair[0] + " / шорт " + pair[1] : "Лонг " + pair[1] + " / шорт " + pair[0]) +
            " · возможный вход после проверки издержек и лимитов."
        : phase === "STOPPED" ? "Порог сигнала для входа |z| ≥ 2."
            : paper ? paper.message + (paper.samples < paper.warmup ? " · " + paper.samples + " / " + paper.warmup : "")
                : "Ожидаем свежие стаканы";
    const empty = byId("chart-empty");
    empty.hidden = !!paper?.history?.length;
    empty.textContent = phase === "STOPPED" ? "Запустите стаканы, чтобы увидеть сигнал" : "График появится после накопления наблюдений";
    draw(paper?.history ?? []);
}

function draw(points) {
    const canvas = byId("chart");
    const rect = canvas.getBoundingClientRect();
    const pixels = window.devicePixelRatio || 1;
    const width = rect.width;
    const height = rect.height;
    const nextWidth = Math.max(1, Math.round(width * pixels));
    const nextHeight = Math.max(1, Math.round(height * pixels));
    if (canvas.width !== nextWidth || canvas.height !== nextHeight) {
        canvas.width = nextWidth;
        canvas.height = nextHeight;
    }
    const ctx = canvas.getContext("2d");
    ctx.setTransform(pixels, 0, 0, pixels, 0, 0);
    ctx.clearRect(0, 0, width, height);
    if (width < 55 || height < 36) return;
    const scale = Math.max(2.5, ...points.map((p) => Math.abs(p.score)));
    const right = width - 36;
    const y = (value) => (height / 2) - value * ((height - 30) / 2) / scale;
    ctx.fillStyle = "#f4e8eb";
    ctx.fillRect(6, y(2), right - 6, y(-2) - y(2));
    ctx.font = "12px Consolas, monospace";
    ctx.lineWidth = 1;
    for (const bound of [-2, 0, 2]) {
        ctx.strokeStyle = bound === 0 ? "#754759" : "#b98492";
        ctx.setLineDash(bound === 0 ? [] : [5, 5]);
        ctx.beginPath();
        ctx.moveTo(6, y(bound));
        ctx.lineTo(right, y(bound));
        ctx.stroke();
        ctx.fillStyle = bound === 0 ? "#54424c" : "#822945";
        ctx.fillText(bound === 2 ? "+2" : bound === -2 ? "−2" : "0", right + 8, y(bound) + 4);
    }
    if (!points.length) return;
    ctx.setLineDash([]);
    ctx.strokeStyle = "#822945";
    ctx.lineWidth = 2;
    ctx.beginPath();
    points.forEach((point, index) => {
        const x = 6 + (right - 6) * index / Math.max(1, points.length - 1);
        if (index) ctx.lineTo(x, y(point.score));
        else ctx.moveTo(x, y(point.score));
    });
    ctx.stroke();
    ctx.fillStyle = "#fff3e7";
    ctx.beginPath();
    ctx.arc(points.length === 1 ? 6 : right, y(points.at(-1).score), 3, 0, Math.PI * 2);
    ctx.fill();
}

function subscribe() {
    if (feed) feed.close();
    feed = new EventSource("/api/events" + (selected ? "?uid=" + encodeURIComponent(selected) : ""));
    feed.onmessage = (event) => {
        connectedToPanel = true;
        render(JSON.parse(event.data));
    };
    feed.onerror = () => {
        connectedToPanel = false;
        connection("Связь с приложением потеряна", "failed");
        byId("market-flow").textContent = "";
        byId("pair-inspector").close();
        byId("execution-message").hidden = true;
        byId("execution-details").hidden = true;
        byId("stock-futures").hidden = true;
        displayTradingStatus(null);
        updateControls();
    };
}

async function control(path, body, error = byId("error")) {
    busy = true;
    error.hidden = true;
    updateControls();
    try {
        const response = await fetch(path + (selected ? "?uid=" + encodeURIComponent(selected) : ""), {
            method: "POST", headers: {"Content-Type": "application/json"}, body: JSON.stringify(body),
        });
        const result = await response.json();
        if (!response.ok) throw new Error(result.error);
        render(result);
        return true;
    } catch (failure) {
        error.textContent = failure.message || "Команда не выполнена";
        error.hidden = false;
        return false;
    } finally {
        busy = false;
        updateControls();
    }
}

byId("settings").addEventListener("click", () => {
    byId("settings-error").hidden = true;
    byId("preferences").showModal();
});
byId("toggle-capture").addEventListener("change", event => {
    const enabled = event.target.checked;
    control(enabled ? "/api/capture/start" : "/api/capture/stop",
        enabled ? {instruments: view.configured, stockFutures: !!view.stockFutures} : {}, byId("settings-error"));
});
byId("toggle-execution").addEventListener("change", event => {
    const enabled = event.target.checked;
    if (enabled && view.execution.mode === "LIVE" && !confirm("Разрешить боту отправлять заявки на реальный счёт?")) {
        updateControls();
        return;
    }
    control("/api/trading/arm", {enabled}, byId("settings-error"));
});
byId("close-execution").addEventListener("click", () => control("/api/trading/close", {}));
byId("confirm-flat").addEventListener("click", () => control("/api/trading/confirm-flat", {}));
const instrumentDialog = byId("instrument-dialog");
function renderInstrumentFields() {
    const futures = byId("instrument-mode").value === "futures";
    byId("stock-pair-fields").hidden = futures;
    byId("stock-futures-fields").hidden = !futures;
    updateControls();
}
byId("instrument-mode").addEventListener("change", renderInstrumentFields);
byId("choose-instruments").addEventListener("click", () => {
    byId("instrument-mode").value = view.stockFutures ? "futures" : "stocks";
    byId("instrument-first").value = view.stockFutures ? "SBER" : view.configured[0] ?? "";
    byId("instrument-second").value = view.stockFutures ? "SBERP" : view.configured[1] ?? "";
    byId("future-stocks").value = view.stockFutures ? view.configured.join(", ") :
        "SBER, GAZP, LKOH, TATN, ROSN, NVTK, GMKN, YDEX, SNGS, CHMF, NLMK, VTBR";
    renderInstrumentFields();
    byId("instrument-error").hidden = true;
    instrumentDialog.showModal();
});
byId("cancel-instruments").addEventListener("click", () => instrumentDialog.close());
instrumentDialog.addEventListener("cancel", (event) => {
    if (busy) event.preventDefault();
});
byId("instrument-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    if (byId("save-instruments").disabled) return;
    const stockFutures = byId("instrument-mode").value === "futures";
    const instruments = stockFutures ? byId("future-stocks").value.trim().toUpperCase().split(/[\s,]+/).filter(Boolean)
        : ["instrument-first", "instrument-second"].map((id) => byId(id).value.trim().toUpperCase());
    if (await control("/api/capture/instruments", {instruments, stockFutures}, byId("instrument-error"))) {
        instrumentDialog.close();
        selected = "";
        focusedPair = null;
        subscribe();
    }
});
byId("market-details").addEventListener("toggle", () => {
    if (view && byId("market-details").open) renderMarket(view.instruments, view.selected);
});
byId("watchlist").addEventListener("click", (event) => {
    const button = event.target.closest("button[data-uid]");
    if (button) {
        selected = button.dataset.uid;
        focusedPair = null;
        subscribe();
    }
});
window.addEventListener("resize", () => draw(view?.paper?.history ?? []));
checkMarketConfiguration();
subscribe();
