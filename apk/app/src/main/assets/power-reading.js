// Read only explicit, unit-bearing meter values from a previously verified room form.
// Never infer a monetary balance from a tariff, a card balance or payment history.
(function readMeter(source) {
    const body = String(source || '').normalize('NFKC').replace(/\s+/g,'').replace(/[−－]/g,'-');
    function one(regex) {
        const values = Array.from(new Set(Array.from(body.matchAll(regex), m => m[1])));
        return values.length === 1 ? values[0] : null;
    }
    const energy = one(/(?:房间当前剩余电量|剩余总电量|剩余用电量|剩余电量|可用电量|剩余度数|当前余电|余电)(?:为|是)?[:：]?(-?\d{1,6}(?:\.\d{1,4})?)(?:千瓦时|度|kWh)/gi);
    const fee = one(/(?:剩余电费(?:金额)?|电费余额|剩余电费款)(?:为|是)?[:：]?[¥￥]?(-?\d{1,6}(?:\.\d{1,4})?)元/g);
    if (energy !== null) return fee === null ? {value:energy,unit:'度'} : {value:energy,unit:'度',fee};
    return fee === null ? null : {value:fee,unit:'元'};
})
