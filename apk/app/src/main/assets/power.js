// Called in the top frame of the official mobile service. No cookies, account
// details, page HTML, URLs or payment amounts are returned to the app.
(function powerStep(profile, run, mode, readMeter, frameDoc, depth = 0) {
    const document = frameDoc || window.document;
    const win = document.defaultView, location = win.location;
    if (location.origin !== 'https://icard.njfu.edu.cn' || !document.body) return {stage:'outside'};
    const clean = text => String(text || '').normalize('NFKC').replace(/\s/g,'').replace(/[－–—]/g,'-');
    const text = node => clean(node && node.innerText);
    const visible = el => el.getClientRects().length && win.getComputedStyle(el).visibility !== 'hidden';
    const all = (root, selector) => Array.from(root.querySelectorAll(selector)).filter(visible);
    const body = text(document.body);
    const title = clean(document.title);
    // Do not navigate away from an active challenge. Never inspect credential values.
    if (all(document,'input[autocomplete=one-time-code],input[placeholder*="验证码"]').length ||
        /请输入短信验证码|请完成身份验证|请使用微信扫码登录/.test(body)) return {stage:'verify'};
    // A help paragraph mentioning "重新登录" also appears on signed-in pages.
    const login = /欢迎登录移动服务平台|请输入登录密码|登录已失效|登录已过期|登录状态失效|会话已过期/.test(body) ||
        all(document,'input[type=password]').length || /^登录$/.test(title) ||
        /^(请先登录|请重新登录|重新登录)[。！!]?$/.test(body) ||
        all(document,'button,a,[role=button],.van-dialog,.van-toast').some(el =>
            /^(请先登录|请重新登录|重新登录|请先登录后再试)[。！!]?$/.test(text(el)));
    if (login) return {stage:'login'};
    const state = win.__njfuPowerStep;
    const s = state && state.run === run ? state : (win.__njfuPowerStep = {run, done:{}});
    const response = stage => ({stage});
    // Find exactly one visible label, using the innermost matching node.
    function label(root, predicate) {
        const list = all(root,'span,div,a,li,p,label,button,strong,b,td,h1,h2,h3,h4,[role=option]')
            .filter(el => el.childElementCount < 5 && predicate(text(el)));
        const leaves = list.filter(el => !list.some(other => other !== el && el.contains(other)));
        return leaves.length === 1 ? leaves[0] : null;
    }
    function clickOnce(key, el) {
        if (!el || s.done[key] || el.disabled || el.closest('[disabled],[aria-disabled=true]')) return false;
        const button = el.closest('button,input[type=submit]');
        if (button && button.type === 'submit' && button.form) return false;
        const link = el.closest('a[href]');
        if (link && !['https:', ''].includes(link.protocol) && !/^javascript:void\(0\);?$/i.test(link.href)) return false;
        if (link && link.protocol === 'https:' && link.origin !== location.origin) return false;
        if (/立即缴费|确认缴费|支付|充值|下单|扣款|提交订单/.test(text(el))) return false;
        s.done[key] = true;
        el.click();
        return true;
    }
    const isHome = /^\/plat\/shouyeUser\/?$/.test(location.pathname) ||
        /^#\/?plat\/shouyeUser\/?(?:\?|$)/i.test(location.hash);
    const onForm = /(选择楼栋|选择楼幢|选择公寓|楼栋|楼幢|宿舍楼)/.test(body) &&
        /(房间|房号|寝室号|宿舍号)/.test(body);
    const xzGroups = new Map([
        ['本部其他公寓用电','其他公寓'],
        ['本部玄武公寓电费','玄武公寓'],
        ['本部研楼及9-13栋照明','研究生楼及9-13幢照明']
    ]);
    const isService = str => str.length <= 50 && (xzGroups.has(str) || /电费|电控|用电|购电/.test(str)) &&
        !/确认|支付|充值|金额|账单|应缴|立即|余额/.test(str);
    // The 2026-12 card portal redirects the old /plat/shouyeUser entry to a
    // three-step charger: campus picker -> building-group picker -> room form.
    const compact = value => clean(value).replace(/[、，,;；]/g,'');
    const campusNames = ['新庄校区','白马校区','淮安校区'];
    const campusHome = /^\/charge-campus\/?$/.test(location.pathname) &&
        campusNames.every(name => body.includes(name)) && /充值|缴费/.test(body);
    const campusList = /^\/charge-campus\/list\/?$/.test(location.pathname) &&
        body.includes('选择楼栋') && body.includes('当前校区');
    function profileCampus() {
        if (!profile) return '';
        const basis = clean(profile.service) + clean(profile.building);
        if (/白马/.test(basis)) return '白马校区';
        if (/淮安/.test(basis)) return '淮安校区';
        if (/新庄|本部/.test(basis)) return '新庄校区';
        return '';
    }
    function campusForButton(button) {
        for (let row = button, depth = 0; row && depth < 5; row = row.parentElement, depth++) {
            const name = campusNames.find(candidate => text(row).includes(candidate));
            if (name) return name;
        }
        return '';
    }
    function buildingInGroup(building, option) {
        const target = clean(building).match(/^(.+?)(\d+)(幢|栋|号楼)$/);
        if (!target) return false;
        return clean(option).split(/[、，,;；]/).some(part => {
            const range = part.match(/^(.+?)(\d+)-(\d+)(幢|栋|号楼)$/);
            if (range) {
                return target[1] === range[1] && target[3] === range[4] &&
                    Number(target[2]) >= Number(range[2]) && Number(target[2]) <= Number(range[3]);
            }
            return part === clean(building);
        });
    }
    if (mode === 'auto' && profile && campusHome) {
        const campus = profileCampus();
        if (!campus) return response('campus');
        const pay = all(document,'button,[role=button]').find(button =>
            text(button) === '缴费' && campusForButton(button) === campus);
        if (clickOnce('campus',pay)) return response('opening');
        return response(s.done.campus ? 'opening' : 'campus');
    }
    if (mode === 'auto' && profile && campusList) {
        const exact = xzGroups.get(profile.service);
        if (exact) {
            if (!body.includes('新庄校区')) return response('campus');
            const item = label(document, t => t === exact);
            if (clickOnce('buildingGroup', item)) return response('opening');
            return response(s.done.buildingGroup ? 'opening' : 'groups');
        }
        const groupName = compact(profile.service)
            .replace(/^(新庄|白马|淮安)(?:校区)?/,'').replace(/电费$/,'');
        const groupMatches = all(document,'p,span,li,div,label').filter(el => {
            const cleanedValue = clean(el.innerText);
            const compactValue = compact(cleanedValue);
            return el.childElementCount === 0 &&
                (buildingInGroup(profile.building, cleanedValue) ||
                    (!!groupName && compactValue === groupName));
        });
        const group = groupMatches.length === 1 ? groupMatches[0] : null;
        if (clickOnce('buildingGroup',group)) return response('opening');
        return response(s.done.buildingGroup ? 'opening' : 'groups');
    }
    if (!onForm) {
        // Some SPA shells render the service in a single same-origin frame. Limit
        // both depth and fan-out; do not read other sites or guess between meters.
        if (depth < 2) {
            const candidates = [];
            for (const frame of all(document,'iframe,frame').slice(0,6)) {
                try {
                    const doc = frame.contentDocument;
                    if (!doc || doc.defaultView.location.origin !== location.origin || !doc.body) continue;
                    if (/楼栋|宿舍电费|缴电费|电费查询|电费缴纳/.test(text(doc.body))) candidates.push(doc);
                } catch (_) {}
            }
            if (candidates.length === 1)
                return powerStep(profile,run,mode,readMeter,candidates[0],depth+1);
            if (candidates.length > 1) return response('unknown');
        }
        if (mode === 'capture') return response('waiting');
        if (profile && !/缴费金额|应缴费用|立即缴费/.test(body)) {
            const item = label(document, t => t === profile.service);
            if (item && isService(profile.service) && clickOnce('service', item)) return response('opening');
        }
        if (isHome && !/立即缴费|缴费金额|应缴费用/.test(body)) {
            const menu = label(document, t => /^(缴电费|宿舍电费|电费查询|电费缴纳)$/.test(t));
            if (clickOnce('menu', menu)) return response('opening');
            if (!menu && clickOnce('apps', label(document, t => t === '全部应用'))) return response('opening');
        }
        return response(s.done.menu || /缴费列表|电控|电费/.test(body) ? 'choose' : 'waiting');
    }

    // Only work on an electricity form. Match its service title as well as room.
    const knownService = profile && (title === profile.service || body.includes(profile.service));
    const header = all(document, 'h1,h2,h3,h4,span,div,p,strong').find(el =>
        el.childElementCount === 0 && isService(text(el)) && (xzGroups.has(text(el)) || /电费$|电控$|用电$/.test(text(el))));
    const specificTitle = isService(title) && !/^(缴电费|电费查询|电费缴纳|宿舍电费)$/.test(title);
    if (profile && xzGroups.has(profile.service) && (xzGroups.has(title) && title !== profile.service ||
        header && xzGroups.has(text(header)) && text(header) !== profile.service)) return response('mismatch');
    const service = knownService ? profile.service : specificTitle ? title : (header ? text(header) : isService(title) ? title : '');
    if (!service || !isService(service)) return response('unknown');
    if (profile && !knownService) return response('mismatch');

    function field(pattern) {
        const tag = label(document, t => pattern.test(t.replace(/[:*]/g,'')));
        if (!tag) return null;
        for (let row = tag.parentElement, i=0; row && row !== document.body && i<5; i++,row=row.parentElement) {
            const info = text(row);
            if (info.length > 100 || /缴费人|输入金额|缴费金额|立即缴费|支付密码|应缴费用/.test(info)) break;
            const controls = all(row, 'select,input:not([type=hidden])');
            if (controls.length > 1) break;
            const ctl = controls[0];
            if (ctl && !['text','tel','number','search','select-one'].includes(ctl.type)) return null;
            const plain = info.replace(text(tag),'').replace(/^[:*]/,'').replace(/确认信息|查询余额|查询电量|查询$/g,'');
            const current = ctl ? clean(ctl.tagName === 'SELECT' ?
                (ctl.selectedOptions[0] || {}).text : ctl.value) : plain;
            if (ctl || plain || row.querySelector('i,svg,[role=combobox]')) return {row,ctl,current,tag};
        }
        return null;
    }
    const building = field(/^(?:选择)?(?:楼栋|楼幢|公寓|宿舍楼|楼号)$/);
    const room = field(/^(?:选择|输入)?(?:房间号?|房号|寝室号?|宿舍号)$/);
    const floor = field(/^(?:选择)?楼层$/);
    if (!building || !room || building.row === room.row) return response('fields');
    function fill(key, f, goal) {
        if (!goal) return 'ok';
        if (!f) return 'fields';
        const popup = all(document,'.van-picker,.van-action-sheet,.van-popup,[role=listbox],.picker-modal,.weui-picker,.vux-popup-picker,.mint-popup,.popup')
            .find(el => !el.contains(f.row));
        if (popup && s.open === key) {
            // A missing meter must never fall back to the selected/default building.
            if (key === 'building' && xzGroups.has(service) && all(popup,'.scroller-item').length &&
                !all(popup,'.scroller-item').some(el => text(el) === goal)) return 'fields';
            const vuxGoal = all(popup,'.scroller-item').find(el => text(el) === goal);
            if (vuxGoal) {
                const column = vuxGoal.closest('.vux-picker-item') || popup;
                const options = all(column,'.scroller-item');
                const goalIndex = options.indexOf(vuxGoal);
                const selectedIndex = options.findIndex(el => el.classList.contains('scroller-item-selected'));
                if (selectedIndex === goalIndex) {
                    if (!s.done['pick'+key]) {
                        s.done['pick'+key] = true;
                        s.pickedAt = Date.now();
                        return 'filling';
                    }
                    if (Date.now() - (s.pickedAt || 0) >= 300 &&
                        clickOnce('done'+key, label(popup,t => /^(确定|完成|确认)$/.test(t)))) return 'filling';
                    return 'picker';
                }
                if (s.vuxKey !== key || Date.now() - (s.vuxAt || 0) >= 1400) {
                    const component = column.querySelector('.scroller-component');
                    const rect = component && component.getBoundingClientRect();
                    const first = options[0] && options[0].getBoundingClientRect();
                    const second = options[1] && options[1].getBoundingClientRect();
                    const step = first && second ? Math.abs(second.top - first.top) : 0;
                    if (rect && rect.height > 0 && step > 4 && step < 100 && goalIndex >= 0 && selectedIndex >= 0) {
                        const x = rect.left + rect.width / 2;
                        const startY = rect.top + rect.height / 2;
                        const delta = -(goalIndex - selectedIndex) * step;
                        const send = (type, y) => component.dispatchEvent(new MouseEvent(type, {
                            bubbles: true, cancelable: true, view: window, clientX: x, clientY: y,
                            screenX: x, screenY: y, pageX: x, pageY: y,
                            button: 0, buttons: type === 'mouseup' ? 0 : 1
                        }));
                        s.vuxKey = key;
                        s.vuxAt = Date.now();
                        send('mousedown', startY);
                        setTimeout(() => send('mousemove', startY - Math.sign(delta)), 25);
                        for (let i = 1; i <= 12; i++) {
                            setTimeout(() => send('mousemove', startY + delta * i / 12), 25 + i * 20);
                        }
                        // Settle before release so the wheel does not coast past the chosen meter.
                        setTimeout(() => send('mousemove', startY + delta), 540);
                        setTimeout(() => send('mouseup', startY + delta), 640);
                    }
                }
                return 'picker';
            }
            const option = label(popup, t => t === goal);
            if (!s.done['pick'+key] && option && clickOnce('pick'+key, option)) {
                s.pickedAt = Date.now();
                return 'filling';
            }
            // Vux scroller animates toward the clicked option before "完成" commits it.
            if (s.done['pick'+key] && Date.now() - (s.pickedAt || 0) >= 700 &&
                clickOnce('done'+key, label(popup,t => /^(确定|完成|确认)$/.test(t)))) return 'filling';
            return 'picker';
        }
        if (f.current === goal) return 'ok';
        const ctl = f.ctl;
        if (s.done['fill'+key]) return 'fields';
        if (ctl && !ctl.disabled && !ctl.readOnly) {
            if (ctl.tagName === 'SELECT') {
                const options = Array.from(ctl.options).filter(o => clean(o.text) === goal && !o.disabled);
                if (options.length !== 1) return 'fields';
                ctl.selectedIndex = options[0].index;
            } else {
                if (/金额|密码|验证码|缴费人|支付/.test(ctl.placeholder || '')) return 'fields';
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(ctl,goal);
            }
            s.done['fill'+key] = true;
            ctl.dispatchEvent(new Event('input',{bubbles:true}));
            ctl.dispatchEvent(new Event('change',{bubbles:true}));
            ctl.dispatchEvent(new Event('blur',{bubbles:true}));
            return 'filling';
        }
        if (key === 'room' && /确认信息/.test(text(f.row)) && !ctl) return 'fields';
        if (s.open !== key) {
            const trigger = ctl || all(f.row,'span,div,p').find(n => n !== f.tag && text(n) === f.current) || f.row;
            if (clickOnce('open'+key,trigger)) { s.open=key; return 'filling'; }
        }
        return 'picker';
    }

    // No menu or field automation after a user starts manual override.
    if (profile && mode === 'auto') {
        for (const [key, f] of [['building',building],['floor',floor],['room',room]]) {
            const result = fill(key, f, profile[key]);
            if (result !== 'ok') return response(result);
        }
    }
    const actual = {service,building:building.current, floor:floor ? floor.current : '',room:room.current};
    if (actual.floor && /请选择|选择楼层/.test(actual.floor)) actual.floor = '';
    if (profile && (actual.building !== profile.building || actual.room !== profile.room ||
        (profile.floor && actual.floor !== profile.floor))) return response('mismatch');
    if (!actual.building || /请选择|选择楼|请选择楼栋/.test(actual.building) || !/\d/.test(actual.room) ||
        !/^[A-Za-z0-9\u4e00-\u9fff-]{1,24}$/.test(actual.room)) return response('fields');
    const meter = readMeter(body);
    const value = meter ? JSON.stringify(meter) : '';
    if (mode === 'auto' && profile && !s.done.lookup) {
        const lookup = label(room.row, t => /^(确认信息|电量查询|查询电量|查询余额|查询)$/.test(t)) ||
            label(document, t => /^(确认信息|电量查询|查询电量|查询余额)$/.test(t));
        if (!lookup) return response('query');
        // Wait until cascaded choices settle before reading. Only query the verified room.
        if (!s.matched) { s.matched = true; return response('filling'); }
        s.before = value;
        if (value) {
            const old = all(document,'span,div,p,td').find(el => el.childElementCount === 0 && readMeter(text(el)));
            if (old) {
                // Some school pages replace the whole result element with the same
                // value. Watching only its old text node then misses a real refresh.
                // An unrelated DOM update must NOT advance the last-confirmed time.
                const observer = new MutationObserver(changes => {
                    if (!changes.some(change => change.target === old || old.contains(change.target) ||
                        Array.from(change.removedNodes).some(node => node === old || node.contains(old)))) return;
                    s.changed = true;
                    observer.disconnect();
                });
                observer.observe(old.parentNode || old, {childList:true,subtree:true,characterData:true});
                setTimeout(() => observer.disconnect(),30000);
            }
        }
        if (!clickOnce('lookup',lookup)) return response('query');
        return response('query');
    }
    // Some lighting pages echo the room in the result. An old result may still
    // be visible while the newly selected room is being looked up.
    const echoed = body.match(/房间号[:：]([A-Za-z0-9-]+)[,，;；。]/);
    if (echoed && echoed[1] !== actual.room) return response('query');
    if (!value) { s.changed=true; return response('query'); }
    if (profile && mode === 'auto' && value === s.before && !s.changed) return response('unchanged');
    return {stage:'reading', profile:actual, ...meter};
})
