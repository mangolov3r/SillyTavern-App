import { eventSource, event_types } from '../../../../script.js';

function sendToApp(title, body) {
    if (window.STAndroid && typeof window.STAndroid.notify === 'function') {
        const shortBody = (body || '').toString().replace(/<[^>]*>/g, '').slice(0, 120);
        window.STAndroid.notify(title, shortBody || '내용을 확인하려면 탭하세요.');
    }
}

function initNotifier() {
    // AI 답변 완료 시 알림
    eventSource.on(event_types.MESSAGE_RECEIVED, (messageId) => {
        setTimeout(() => {
            sendToApp('SillyTavern 답변 도착', '새 메시지가 도착했습니다. (클릭하여 확인)');
        }, 1500);
    });

    // 오류 발생 시 알림 (전역 에러 감지)
    window.addEventListener('error', (event) => {
        sendToApp('SillyTavern 오류 발생', event.message || '알 수 없는 오류가 발생했습니다.');
    });

    window.addEventListener('unhandledrejection', (event) => {
        const msg = event.reason?.message || String(event.reason || '요청 처리 중 오류 발생');
        sendToApp('SillyTavern 오류 발생', msg);
    });

    console.log('[Android App Notifier] Ready.');
}

jQuery(() => {
    initNotifier();
});
