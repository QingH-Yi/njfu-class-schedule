(function study(key) {
    const host = location.hostname;
    const site = key === 'chaoxing' ? 'chaoxing.com' : 'jwxt.njfu.edu.cn';
    if (location.protocol !== 'https:' || (host !== site && !host.endsWith('.'+site))) return null;
    const docs = [document];
    for (let i = 0; i < docs.length && i < 32; i++) {
        for (const frame of docs[i].querySelectorAll('iframe,frame')) {
            try {
                const child = frame.contentDocument;
                if (child && !docs.includes(child) && docs.length<32 && frame.getClientRects().length) docs.push(child);
            } catch (_) {} // Cross-origin windows belong to the school's site, not to this script.
        }
    }
    const visible = (doc, selector) => Array.from(doc.querySelectorAll(selector)).filter(el =>
        el.getClientRects().length && el.ownerDocument.defaultView.getComputedStyle(el).visibility !== 'hidden');
    const text = el => (el.innerText || '').trim();
    if (site === 'jwxt.njfu.edu.cn') {
        const choices = key === 'evaluation'
            ? ['课程评教','学生评教','网上评教','教学评价','教学评价管理','教学质量评价']
            : ['网上选课','进入选课','学生选课','选课中心','选课管理'];
        for (const doc of docs) {
            const links = visible(doc,'a,[data-url],[role=menuitem],li[onclick],span[onclick],div[onclick]');
            for (const title of choices) {
                const targets = links.filter(el => text(el).replace(/\s+/g,'') === title &&
                    !el.closest('form') && !/submit|save|delete|logout/i.test(el.getAttribute('href') || ''));
                if (targets.length === 1) {
                    // A school's onclick may open a real popup or submit a form. Only point
                    // out the matching item; the student supplies the actual click/gesture.
                    const target = targets[0];
                    if (doc.defaultView.frameElement) doc.defaultView.frameElement.scrollIntoView({block:'nearest'});
                    target.scrollIntoView({block:'center',inline:'nearest'});
                    target.style.outline = '3px solid #167847';
                    target.style.outlineOffset = '2px';
                    return true;
                }
            }
        }
        return false;
    }
    const titles = new Set();
    let empty = false;
    for (const doc of docs) {
        if (!doc.body || !/作业|任务/.test(text(doc.body)) || visible(doc,'input[type=password]').length) continue;
        empty = empty || /暂无(?:待交|未交|未完成|待完成)?作业|没有待交作业|未完成作业\s*[(（]0[)）]/.test(text(doc.body));
        const statuses = visible(doc,'span,strong,em,td,div,p,i').filter(el =>
            /^(未完成|待完成|未提交|待提交|未交|待交|未做|待做|未作答|未开始|待作答)$/.test(text(el)));
        for (const status of statuses) {
            let row = status.parentElement;
            for (let i=0; i<5 && row && row !== doc.body; i++,row=row.parentElement) {
                if (text(row).length > 450 || statuses.filter(el => row.contains(el) && el.childElementCount===0).length > 1) break;
                const item = visible(row,'[class*=title i],[class*=name i],h3,h4,h5,a,td,[title]').find(el => {
                    const name = text(el);
                    return !el.contains(status) && name && name.length <= 96 && !/^(查看|进入|详情|作业|任务|更多|去完成|去做|开始|全部|未完成|未做|已完成|待交|未提交|截止|状态|\d+$)/.test(name)
                        && !/密码|账号|学号|手机号|验证码|\d{9,}/.test(name);
                });
                if (item) { titles.add(text(item).replace(/\s+/g,' ')); break; }
            }
        }
    }
    return {list:titles.size>0 || empty,empty,titles:Array.from(titles).slice(0,100)};
})
