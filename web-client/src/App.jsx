import { useEffect, useRef, useState } from 'react';
import { Link, Navigate, Route, Routes } from 'react-router';
import { asset, json, request } from './api.js';

function App() {
    const [user, setUser] = useState(null);
    const [checking, setChecking] = useState(true);
    const [notice, setNotice] = useState('');
    const expired = () => setUser(null);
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
    return <><header className="header"><Link className="home" to="/">HOME</Link>{user && <nav><Link to="/profile">Profile</Link><button onClick={logout}>Logout</button></nav>}</header>
        {notice && <div className="notice" role="alert">{notice}<button onClick={() => setNotice('')} aria-label="Dismiss">×</button></div>}
        {checking ? <p className="center">Loading…</p> : <Routes>
            <Route path="/login" element={user ? <Navigate to="/" replace /> : <Login onLogin={setUser} />} />
            <Route path="/" element={user ? <Videos onExpired={expired} /> : <Navigate to="/login" replace />} />
            <Route path="/profile" element={user ? <Profile user={user} onUpdate={setUser} onExpired={expired} /> : <Navigate to="/login" replace />} />
            <Route path="*" element={<Navigate to={user ? '/' : '/login'} replace />} />
        </Routes>}</>;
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
    return <main className="form-panel profile-panel login-panel"><form onSubmit={submit}><h1>Login</h1><label>Username<input required autoComplete="username" value={username} onChange={e => setUsername(e.target.value)} /></label><label>Password<input required type="password" autoComplete="current-password" value={password} onChange={e => setPassword(e.target.value)} /></label>{error && <p className="error" role="alert">{error}</p>}<div className="right"><button className="primary" disabled={busy}>{busy ? 'Logging in…' : 'Login'}</button></div></form></main>;
}

function Profile({ user, onUpdate, onExpired }) {
    const [name, setName] = useState(user.name); const [username, setUsername] = useState(user.username); const [password, setPassword] = useState(''); const [message, setMessage] = useState(''); const [busy, setBusy] = useState(false);
    async function submit(event) {
        event.preventDefault(); setBusy(true); setMessage('');
        try { const data = { name, username }; if (password) data.password = password; await request('/api/user', json('PUT', data)); onUpdate({ ...user, name, username }); setPassword(''); setMessage('Profile updated.'); }
        catch (error) { if (error.status === 401) onExpired(); else setMessage(error.message); } finally { setBusy(false); }
    }
    return <main className="form-panel profile-panel"><form onSubmit={submit}><h1>Profile</h1><label>Name<input required value={name} onChange={e => setName(e.target.value)} /></label><label>Username<input required autoComplete="username" value={username} onChange={e => setUsername(e.target.value)} /></label><label>New password (optional)<input type="password" autoComplete="new-password" value={password} onChange={e => setPassword(e.target.value)} /></label>{message && <p role="status">{message}</p>}<div className="right"><button className="primary" disabled={busy}>Save</button></div></form></main>;
}

function Videos({ onExpired }) {
    const [videos, setVideos] = useState([]); const [loading, setLoading] = useState(true); const [message, setMessage] = useState(''); const [file, setFile] = useState(null); const [uploading, setUploading] = useState(false);
    const [dragging, setDragging] = useState(false); const [uploadProgress, setUploadProgress] = useState(0); const [uploadResult, setUploadResult] = useState(null);
    const resultTimerRef = useRef(null); const refreshRef = useRef(() => {}); const uploadRef = useRef(null); const fileInputRef = useRef(null);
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
        return () => { stopped = true; clearTimeout(timer); clearTimeout(resultTimerRef.current); controller?.abort(); uploadRef.current?.abort(); document.removeEventListener('visibilitychange', visible); };
    }, []);
    async function upload(event) {
        event.preventDefault(); if (!file || uploading) return;
        if (!/\.(mp4|mov)$/i.test(file.name) || file.size <= 0 || file.size > 2147483648) { setMessage('Choose a non-empty MP4 or MOV file up to 2 GiB.'); return; }
        setUploading(true); setUploadProgress(0); setUploadResult(null);
        const xhr = new XMLHttpRequest(); uploadRef.current = xhr;
        xhr.open('POST', '/api/upload-video');
        xhr.setRequestHeader('Content-Type', 'application/octet-stream');
        xhr.setRequestHeader('Filename', encodeURIComponent(file.name));
        xhr.upload.onprogress = event => { if (event.lengthComputable) setUploadProgress(Math.round(event.loaded * 100 / event.total)); };
        xhr.onload = () => {
            setUploading(false); uploadRef.current = null;
            if (xhr.status >= 200 && xhr.status < 300) {
                setFile(null); setUploadResult({ success: true, text: 'Upload complete' }); refreshRef.current();
            } else {
                let text = xhr.status === 401 ? 'Unauthorized' : 'Upload failed. Please try again.';
                try { text = xhr.status === 401 ? text : JSON.parse(xhr.responseText).message || text; } catch { /* keep the default message */ }
                setUploadResult({ success: false, text });
                if (xhr.status === 503) refreshRef.current();
            }
            resultTimerRef.current = setTimeout(() => { setUploadResult(null); if (xhr.status === 401) onExpired(); }, 3000);
        };
        xhr.onerror = () => { setUploading(false); uploadRef.current = null; setUploadResult({ success: false, text: 'Unable to connect. Please try again.' }); resultTimerRef.current = setTimeout(() => setUploadResult(null), 3000); };
        xhr.onabort = () => { setUploading(false); uploadRef.current = null; };
        xhr.send(file);
    }
    return <main className="content"><form className={`upload${dragging ? ' upload--dragging' : ''}${uploadResult ? (uploadResult.success ? ' upload--success' : ' upload--error') : ''}`} style={uploading ? { background: `linear-gradient(to right, #cce3f3 ${uploadProgress}%, white ${uploadProgress}%)` } : undefined} onSubmit={upload} onDragOver={e => { e.preventDefault(); if (!uploading && e.dataTransfer.types.includes('Files')) setDragging(true); }} onDragLeave={e => { if (!e.currentTarget.contains(e.relatedTarget)) setDragging(false); }} onDrop={e => { e.preventDefault(); setDragging(false); if (!uploading && e.dataTransfer.files.length) setFile(e.dataTransfer.files[0]); }}>{uploadResult ? <div className="upload-result" role="status">{uploadResult.text}</div> : <><button type="button" className="choose-icon" disabled={uploading} onClick={() => fileInputRef.current.click()} aria-label="Choose a video file"><svg width="60" height="60" viewBox="0 0 31 31" aria-hidden="true" fill="none" stroke="#0d3046" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round"><path d="M24.498 18.507 L24.494 22.507 C24.494 23.038 24.283 23.546 23.907 23.921 23.532 24.296 23.023 24.506 22.493 24.506 L8.493 24.494 C7.962 24.494 7.454 24.283 7.079 23.907 6.704 23.532 6.494 23.023 6.494 22.493 L6.498 18.493" /><path d="M20.503 11.504 L15.507 6.5 10.503 11.496" /><path d="M15.507 6.5 L15.498 18.5" /></svg></button>{uploading && <div className="upload-percentage" role="status">{uploadProgress}%</div>}{!uploading && <div className="choose"><button type="button" className="choose-file" disabled={uploading} onClick={() => fileInputRef.current.click()}><strong>{file ? file.name : 'Choose a video file'}</strong>{!file && ' or drag and drop it here.'}</button>{file && !uploading && <button className="primary">Upload</button>}</div>}<input ref={fileInputRef} type="file" accept=".mp4,.mov" hidden onChange={e => { if (e.target.files.length) setFile(e.target.files[0]); e.target.value = ''; }} />{!uploading && <p>MP4 or MOV · Maximum file size: 2 GiB</p>}{uploading && <p className="upload-status">{uploadProgress === 100 ? 'Finishing upload' : 'Uploading'} <strong>{file.name}</strong> <button className="upload-cancel" type="button" onClick={() => uploadRef.current?.abort()}>Cancel</button></p>}</>}</form>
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
    const [dimensionErrors, setDimensionErrors] = useState({});
    async function mutate(path, options) {
        setBusy(true); setMessage('');
        try { await request(path, options); refresh(); }
        catch (error) { if (error.status === 401) onExpired(); else { setMessage(error.message); if (error.status === 409 || error.status === 503) refresh(); } } finally { setBusy(false); }
    }
    function resize(event) {
        event.preventDefault(); const w = Number(width); const h = Number(height);
        const errors = {};
        for (const [field, value, limit] of [['width', w, video.dimensions.width], ['height', h, video.dimensions.height]]) {
            if (!Number.isInteger(value) || value <= 0) errors[field] = 'Enter a positive whole number.';
            else if (value % 2) errors[field] = `Use an even number, for example ${value - 1 > 0 ? value - 1 : 2}.`;
            else if (value >= limit) errors[field] = `Must be less than ${limit}.`;
        }
        setDimensionErrors(errors);
        if (Object.keys(errors).length) return;
        mutate('/api/video/resize', json('PUT', { videoId: video.videoId, width: w, height: h }));
    }
    return <article className="video"><div className="video-main"><div className="video-preview">{ready ? <><img className="thumbnail" src={asset(video.videoId, 'thumbnail')} alt={`Thumbnail of ${video.name}`} /></> : <div className="thumbnail placeholder">Video</div>}</div><div className="details"><h3>{video.name}</h3><p>{video.dimensions ? `${video.dimensions.width} × ${video.dimensions.height}` : 'Dimensions pending'} · {video.extension?.toUpperCase()}{video.durationSeconds != null && ` · ${Math.round(video.durationSeconds)} s`}</p>{ready && <p><a href={asset(video.videoId, 'original')}>Download Video</a></p>}{video.analysis?.status === 'FAILED' && <p>Analysis: <Status value={video.analysis} /></p>}</div><div className="actions">{ready && <><button className="primary" onClick={() => setOpen(!open)}>Resize Video</button>{video.hasAudio && (audio?.status === 'COMPLETED' ? <a className="primary" href={asset(video.videoId, 'audio')}>Download Audio</a> : ['NOT_REQUESTED', 'FAILED'].includes(audio?.status) && <button className="primary" disabled={busy} onClick={() => mutate(`/api/video/extract-audio?${new URLSearchParams({ videoId: video.videoId })}`, { method: 'PATCH' })}>{audio.status === 'FAILED' ? 'Retry Audio' : 'Extract Audio'}</button>)}</>}</div></div>
        {ready && ((!video.hasAudio) || (audio && ['QUEUED', 'PROCESSING', 'FAILED'].includes(audio.status))) && <div className="processing">{audio && ['QUEUED', 'PROCESSING', 'FAILED'].includes(audio.status) && <p>Audio: <Status value={audio} /></p>}{!video.hasAudio && <p>No audio track</p>}</div>}
        {open && ready && <dialog className="resize-dialog" ref={element => { if (element && !element.open) element.showModal(); }} onCancel={() => setOpen(false)} aria-labelledby={`resize-title-${video.videoId}`}><div className="resize-header"><h4 id={`resize-title-${video.videoId}`}>Resize {video.name}</h4><button type="button" className="resize-close" onClick={() => setOpen(false)} aria-label="Close">×</button></div><div className="resize-body"><p>Specify a new width and height:</p><form onSubmit={resize} noValidate><div className="resize-fields"><div className="dimension-field"><input aria-label="Width" aria-invalid={Boolean(dimensionErrors.width)} aria-describedby={dimensionErrors.width ? `width-error-${video.videoId}` : undefined} placeholder="width" type="number" min="2" step="2" required value={width} onChange={e => { setWidth(e.target.value); setDimensionErrors(errors => ({ ...errors, width: undefined })); }} />{dimensionErrors.width && <span className="dimension-error" id={`width-error-${video.videoId}`}>{dimensionErrors.width}</span>}</div><span>×</span><div className="dimension-field"><input aria-label="Height" aria-invalid={Boolean(dimensionErrors.height)} aria-describedby={dimensionErrors.height ? `height-error-${video.videoId}` : undefined} placeholder="height" type="number" min="2" step="2" required value={height} onChange={e => { setHeight(e.target.value); setDimensionErrors(errors => ({ ...errors, height: undefined })); }} />{dimensionErrors.height && <span className="dimension-error" id={`height-error-${video.videoId}`}>{dimensionErrors.height}</span>}</div><button className="primary" disabled={busy}>Resize</button></div></form>{message && <p className="error" role="alert">{message}</p>}<h4>Your Resizes:</h4><div className="resize-list">{Object.entries(video.resizes || {}).map(([dimensions, state]) => <p key={dimensions}>{dimensions} {state.status !== 'COMPLETED' && <Status value={state} />} {state.status === 'COMPLETED' ? <a href={asset(video.videoId, 'resize', dimensions)}>Download</a> : state.status === 'FAILED' && <button disabled={busy} onClick={() => { const [w, h] = dimensions.split('x').map(Number); mutate('/api/video/resize', json('PUT', { videoId: video.videoId, width: w, height: h })); }}>Retry</button>}</p>)}</div></div></dialog>}{!open && message && <p className="error" role="alert">{message}</p>}</article>;
}
export default App;
