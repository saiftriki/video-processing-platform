import { useEffect, useRef, useState } from 'react';
import { asset, json, request } from './api.js';

function App() {
    const [user, setUser] = useState(null);
    const [checking, setChecking] = useState(true);
    const [page, setPage] = useState('videos');
    const [notice, setNotice] = useState('');
    const expired = () => { setUser(null); setPage('videos'); };
    useEffect(() => {
        const controller = new AbortController();
        request('/api/user', { signal: controller.signal }).then(setUser).catch(error => {
            if (error.name !== 'AbortError' && error.status !== 401) setNotice(error.message);
        }).finally(() => { if (!controller.signal.aborted) setChecking(false); });
        return () => controller.abort();
    }, []);
    async function logout() {
        try { await request('/api/logout', { method: 'DELETE' }); expired(); }
        catch (error) { if (error.status === 401) expired(); else setNotice(error.message); }
    }
    return <><header className="header"><button className="home" onClick={() => setPage('videos')}>Home</button>{user && <nav><button onClick={() => setPage('videos')}>Videos</button><button onClick={() => setPage('profile')}>Profile</button><button onClick={logout}>Logout</button></nav>}</header>
        {notice && <div className="notice" role="alert">{notice}<button onClick={() => setNotice('')} aria-label="Dismiss">×</button></div>}
        {checking ? <p className="center">Loading…</p> : !user ? <Login onLogin={setUser} /> : page === 'profile' ? <Profile user={user} onUpdate={setUser} onExpired={expired} /> : <Videos onExpired={expired} />}</>;
}

function Login({ onLogin }) {
    const [username, setUsername] = useState(''); const [password, setPassword] = useState('');
    const [error, setError] = useState(''); const [busy, setBusy] = useState(false);
    async function submit(event) {
        event.preventDefault(); setBusy(true); setError('');
        try { await request('/api/login', json('POST', { username, password })); onLogin(await request('/api/user')); }
        catch (err) { setError(err.status === 401 ? 'Username or password is incorrect.' : err.message); }
        finally { setBusy(false); }
    }
    return <main className="form-panel"><form onSubmit={submit}><h1>Login</h1><label>Username<input required autoComplete="username" value={username} onChange={e => setUsername(e.target.value)} /></label><label>Password<input required type="password" autoComplete="current-password" value={password} onChange={e => setPassword(e.target.value)} /></label>{error && <p className="error" role="alert">{error}</p>}<div className="right"><button className="primary" disabled={busy}>{busy ? 'Logging in…' : 'Login'}</button></div></form></main>;
}

function Profile({ user, onUpdate, onExpired }) {
    const [name, setName] = useState(user.name); const [username, setUsername] = useState(user.username); const [password, setPassword] = useState(''); const [message, setMessage] = useState(''); const [busy, setBusy] = useState(false);
    async function submit(event) {
        event.preventDefault(); setBusy(true); setMessage('');
        try { const data = { name, username }; if (password) data.password = password; await request('/api/user', json('PUT', data)); onUpdate({ ...user, name, username }); setPassword(''); setMessage('Profile updated.'); }
        catch (error) { if (error.status === 401) onExpired(); else setMessage(error.message); } finally { setBusy(false); }
    }
    return <main className="form-panel"><form onSubmit={submit}><h1>Profile</h1><label>Name<input required value={name} onChange={e => setName(e.target.value)} /></label><label>Username<input required autoComplete="username" value={username} onChange={e => setUsername(e.target.value)} /></label><label>New password (optional)<input type="password" autoComplete="new-password" value={password} onChange={e => setPassword(e.target.value)} /></label>{message && <p role="status">{message}</p>}<div className="right"><button className="primary" disabled={busy}>Save</button></div></form></main>;
}

function Videos({ onExpired }) {
    const [videos, setVideos] = useState([]); const [loading, setLoading] = useState(true); const [message, setMessage] = useState(''); const [file, setFile] = useState(null); const [uploading, setUploading] = useState(false);
    const refreshRef = useRef(() => {}); const uploadRef = useRef(null);
    useEffect(() => {
        let stopped = false; let timer; let controller; let running = false; let refreshPending = false;
        async function refresh() {
            if (stopped) return;
            if (running) { refreshPending = true; return; }
            clearTimeout(timer); running = true; controller = new AbortController();
            try { const data = await request('/api/videos', { signal: controller.signal }); if (!stopped) { setVideos(data); setMessage(''); } }
            catch (error) { if (!stopped && error.name !== 'AbortError') { if (error.status === 401) onExpired(); else setMessage('Connection lost. Retrying…'); } }
            finally { running = false; if (!stopped) { setLoading(false); if (refreshPending) { refreshPending = false; refresh(); } else if (!document.hidden) timer = setTimeout(refresh, 2000); } }
        }
        refreshRef.current = refresh;
        const visible = () => { if (!document.hidden) refresh(); else clearTimeout(timer); };
        document.addEventListener('visibilitychange', visible); refresh();
        return () => { stopped = true; clearTimeout(timer); controller?.abort(); uploadRef.current?.abort(); document.removeEventListener('visibilitychange', visible); };
    }, []);
    async function upload(event) {
        event.preventDefault(); if (!file || uploading) return;
        if (!/\.(mp4|mov)$/i.test(file.name) || file.size <= 0 || file.size > 2147483648) { setMessage('Choose a non-empty MP4 or MOV file up to 2 GiB.'); return; }
        setUploading(true); uploadRef.current = new AbortController();
        try { await request('/api/upload-video', { method: 'POST', headers: { 'Content-Type': 'application/octet-stream', Filename: encodeURIComponent(file.name) }, body: file, signal: uploadRef.current.signal }); setFile(null); refreshRef.current(); }
        catch (error) { if (error.name !== 'AbortError') { if (error.status === 401) onExpired(); else { setMessage(error.message); if (error.status === 503) refreshRef.current(); } } } finally { setUploading(false); }
    }
    return <main className="content"><form className="upload" onSubmit={upload} onDragOver={e => e.preventDefault()} onDrop={e => { e.preventDefault(); if (!uploading) setFile(e.dataTransfer.files[0]); }}><div className="upload-icon" aria-hidden="true">↑</div><label className="choose"><strong>{file ? file.name : 'Choose a video file'}</strong>{!file && ' or drag and drop it here.'}<input type="file" accept=".mp4,.mov" disabled={uploading} onChange={e => setFile(e.target.files[0])} /></label><p>MP4 or MOV · up to 2 GiB</p>{file && !uploading && <button className="primary">Upload</button>}{uploading && <p>Uploading… <button type="button" onClick={() => uploadRef.current?.abort()}>Cancel</button></p>}</form>
        <h2>Your Videos</h2>{message && <p className="error" role="status">{message}</p>}{loading ? <p>Loading…</p> : !videos.length ? <p>You have not uploaded any videos yet. Choose a video above to get started.</p> : videos.map(video => <VideoCard key={video.videoId} video={video} refresh={() => refreshRef.current()} onExpired={onExpired} />)}</main>;
}

function Status({ value }) {
    if (!value) return null;
    const label = { NOT_REQUESTED: 'Not requested', QUEUED: 'Waiting for a worker', PROCESSING: 'Processing', COMPLETED: 'Done', FAILED: 'Failed' }[value.status] || value.status;
    return <span className="status">{label}{value.status === 'PROCESSING' && <> <progress max="100" value={value.progress || 0} /> {value.progress || 0}%</>}{value.status === 'FAILED' && value.error && <span className="error"> — {value.error}</span>}</span>;
}

function VideoCard({ video, refresh, onExpired }) {
    const [open, setOpen] = useState(false); const [width, setWidth] = useState(''); const [height, setHeight] = useState(''); const [busy, setBusy] = useState(false); const [message, setMessage] = useState('');
    const ready = video.analysis?.status === 'COMPLETED'; const audio = video.extractedAudio;
    async function mutate(path, options) {
        setBusy(true); setMessage('');
        try { await request(path, options); refresh(); }
        catch (error) { if (error.status === 401) onExpired(); else { setMessage(error.message); if (error.status === 409 || error.status === 503) refresh(); } } finally { setBusy(false); }
    }
    function resize(event) {
        event.preventDefault(); const w = Number(width); const h = Number(height);
        if (!Number.isInteger(w) || !Number.isInteger(h) || w <= 0 || h <= 0 || w % 2 || h % 2 || w >= video.dimensions.width || h >= video.dimensions.height) { setMessage('Dimensions must be positive even integers smaller than the original.'); return; }
        mutate('/api/video/resize', json('PUT', { videoId: video.videoId, width: w, height: h }));
    }
    return <article className="video"><div className="video-main">{ready ? <img className="thumbnail" src={asset(video.videoId, 'thumbnail')} alt={`Thumbnail of ${video.name}`} /> : <div className="thumbnail placeholder">Video</div>}<div className="details"><h3>{video.name}</h3><p>{video.dimensions ? `${video.dimensions.width} × ${video.dimensions.height}` : 'Dimensions pending'} · {video.extension?.toUpperCase()}{video.durationSeconds != null && ` · ${Math.round(video.durationSeconds)} s`}</p><p>Analysis: <Status value={video.analysis} /></p></div><div className="actions">{ready && <><button className="primary" onClick={() => setOpen(!open)}>Resize Video</button><a className="primary" href={asset(video.videoId, 'original')}>Download Video</a></>}</div></div>
        {ready && <div className="processing"><p>Audio: <Status value={audio} /> {audio?.status === 'COMPLETED' ? <a href={asset(video.videoId, 'audio')}>Download Audio</a> : video.hasAudio && ['NOT_REQUESTED', 'FAILED'].includes(audio?.status) && <button disabled={busy} onClick={() => mutate(`/api/video/extract-audio?${new URLSearchParams({ videoId: video.videoId })}`, { method: 'PATCH' })}>{audio.status === 'FAILED' ? 'Retry' : 'Extract Audio'}</button>}</p>{!video.hasAudio && <p>No audio track</p>}{Object.entries(video.resizes || {}).map(([dimensions, state]) => <p key={dimensions}>{dimensions}: <Status value={state} /> {state.status === 'COMPLETED' ? <a href={asset(video.videoId, 'resize', dimensions)}>Download</a> : state.status === 'FAILED' && <button disabled={busy} onClick={() => { const [w, h] = dimensions.split('x').map(Number); mutate('/api/video/resize', json('PUT', { videoId: video.videoId, width: w, height: h })); }}>Retry</button>}</p>)}</div>}
        {open && ready && <form className="resize" onSubmit={resize}><h4>Resize {video.name}</h4><p>Exact dimensions may distort the image.</p><div className="resize-fields"><label>Width<input type="number" min="2" step="2" required value={width} onChange={e => setWidth(e.target.value)} /></label><label>Height<input type="number" min="2" step="2" required value={height} onChange={e => setHeight(e.target.value)} /></label><button className="primary" disabled={busy}>Resize</button></div></form>}{message && <p className="error" role="alert">{message}</p>}</article>;
}
export default App;
