/*
 * login หมดอายุระหว่างเปิดหน้าค้างไว้ (เกิดทุกครั้งที่ deploy เพราะ session อยู่ใน memory)
 *
 * เดิมเซิร์ฟเวอร์ตอบ redirect ไป /login แล้ว fetch วน redirect จนล้มเงียบ ๆ modal ปิดเหมือนบันทึกสำเร็จ
 * ทั้งที่ไม่มีอะไรถูกบันทึก — อันตรายสุดคือยกเลิก booking เพราะ PIN ยังเปิดตู้ได้
 * ตอนนี้เซิร์ฟเวอร์ตอบ 401 (ดู SecurityConfig) แล้วทุกหน้าจัดการที่ไฟล์นี้ที่เดียว
 */
(function () {
    let warned = false;

    function expired(isSave) {
        // หน้าที่ refresh เองพาไป login เลย (หน้า login บอกเหตุผล) · คำขอบันทึกต้องแจ้งเสมอ แม้หน้ากำลังจะเปลี่ยนอยู่แล้ว
        if (isSave && !warned) {
            warned = true;
            alert('หมดเวลาเข้าสู่ระบบ — รายการล่าสุดยังไม่ได้บันทึก\nกรุณา login แล้วทำใหม่อีกครั้ง');
        }
        window.location = '/login?expired';
    }

    const originalFetch = window.fetch;
    window.fetch = function (input, init) {
        const url = new URL(input instanceof Request ? input.url : input, window.location.href);
        if (url.origin !== window.location.origin) return originalFetch.call(window, input, init);

        const request = new Request(input, init);
        request.headers.set('X-Requested-With', 'XMLHttpRequest');
        return originalFetch.call(window, request).then(response => {
            if (response.status !== 401) return response;
            expired(request.method !== 'GET');
            return new Promise(() => {});   // ไม่ให้โค้ดของหน้าทำต่อเหมือนสำเร็จ
        });
    };

    // beforeOnLoad + preventDefault: htmx จะไม่ swap และไม่เรียก response-error ของหน้า จึงไม่แจ้งซ้ำ
    document.addEventListener('htmx:beforeOnLoad', event => {
        if (event.detail.xhr.status !== 401) return;
        event.preventDefault();
        expired(event.detail.requestConfig.verb !== 'get');
    });
})();
