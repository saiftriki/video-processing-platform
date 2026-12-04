export async function request(path, options = {}) {
    const response = await fetch(path, { credentials: 'same-origin', ...options });
    if (!response.ok) {
        let data;
        try { data = await response.json(); } catch { data = {}; }
        const error = new Error(data.message || 'Unable to connect. Please try again.');
        error.status = response.status;
        throw error;
    }
    if (response.status === 204) return null;
    return response.json();
}

export function json(method, body) {
    return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
}

export function asset(videoId, type, dimensions) {
    const query = new URLSearchParams({ videoId, type });
    if (dimensions) query.set('dimensions', dimensions);
    return `/api/get-video-asset?${query}`;
}
