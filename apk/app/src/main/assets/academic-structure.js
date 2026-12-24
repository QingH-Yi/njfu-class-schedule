(function () {
    // Structure only: never inspect cell/header contents or input values, never emit URLs.
    if(location.origin!=='https://jwxt.njfu.edu.cn') return null;
    const docs=[document];
    const seen={tables:0,headed:0,forms:0,blocked:0,ajax:0,widgets:0,rows:0};
    for(let i=0;i<docs.length && i<12;i++) {
        const doc=docs[i], tables=Array.from(doc.querySelectorAll('table'));
        seen.tables+=tables.length;
        seen.headed+=tables.filter(t=>t.querySelector('thead,th,[role=columnheader]')).length;
        seen.forms+=doc.querySelectorAll('form').length;
        seen.ajax+=tables.filter(t=>t.hasAttribute('data-url')||t.hasAttribute('lay-data')).length;
        seen.widgets+=doc.querySelectorAll('.layui-table-view,.dataTables_wrapper,[role=grid]').length;
        seen.rows+=tables.filter(t=>t.querySelector('tbody tr td')).length;
        for(const frame of doc.querySelectorAll('iframe,frame')) {
            try {
                const child=frame.contentDocument;
                if(child&&child.location.origin===location.origin&&docs.length<12&&!docs.includes(child)) docs.push(child);
                else if(!child) seen.blocked++;
            } catch (_) {seen.blocked++;}
        }
    }
    return [seen.tables,seen.headed,seen.forms,docs.length-1,seen.blocked,seen.ajax,seen.widgets,seen.rows].map(n=>Math.min(99,n));
})
