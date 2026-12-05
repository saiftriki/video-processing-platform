#!/usr/bin/env python3
import json
import shutil
import socket
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT / 'data'
STORAGE = ROOT / 'storage'
BROKER_DATA = ROOT / 'runtime' / 'artemis' / 'data'


def check_stopped():
    processes = subprocess.run(['ps', '-eo', 'args'], capture_output=True, text=True, check=True).stdout
    names = ('main-server-0.1.0-SNAPSHOT.jar', 'storage-server-0.1.0-SNAPSHOT.jar',
             'video-worker-0.1.0-SNAPSHOT.jar', 'org.apache.activemq.artemis.boot.Artemis')
    if any(name in line for line in processes.splitlines() for name in names):
        raise RuntimeError('Arrêtez le broker, les serveurs et tous les workers avant de continuer.')
    for port in (8080, 50051, 50052, 61616):
        with socket.socket() as sock:
            sock.settimeout(0.5)
            if sock.connect_ex(('127.0.0.1', port)) == 0:
                raise RuntimeError(f'Le port {port} est occupé. Arrêtez les services avant de continuer.')


def safe_path(path):
    if path.is_symlink() or path.resolve() != path:
        raise RuntimeError(f'Chemin non pris en charge : {path}')


def empty_json(name):
    path = DATA / name
    safe_path(path)
    if not path.is_file():
        raise RuntimeError(f'Fichier absent : {path}')
    with path.open(encoding='utf-8') as file:
        if not isinstance(json.load(file), list):
            raise RuntimeError(f'Format inattendu : {path}')
    path.write_text('[]\n', encoding='utf-8')


def remove_directory(path):
    safe_path(path)
    if path.exists():
        shutil.rmtree(path)


def main():
    print('1. Tout réinitialiser : comptes, sessions, vidéos, fichiers et données Artemis')
    print('2. Supprimer les sessions uniquement')
    print('3. Supprimer toutes les vidéos, leurs jobs, les fichiers et données Artemis')
    print('4. Supprimer les comptes et toutes leurs données')
    print('0. Annuler')
    choice = input('Choix : ').strip()
    if choice == '0':
        return
    if choice not in {'1', '2', '3', '4'}:
        raise RuntimeError('Choix invalide')
    print('Utilise uniquement les chemins locaux par défaut : data/, storage/ et runtime/artemis/data/.')
    print('Les options 1, 3 et 4 effacent toutes les files et données persistantes de cette instance Artemis.')
    print('Ne pas utiliser avec des chemins ou services personnalisés ou distants.')
    check_stopped()
    if input('Tapez SUPPRIMER pour confirmer : ').strip() != 'SUPPRIMER':
        print('Annulé')
        return
    check_stopped()
    for path in (DATA, STORAGE, BROKER_DATA):
        safe_path(path)
    if choice == '2':
        empty_json('sessions.json')
    elif choice == '3':
        for name in ('users.json', 'sessions.json', 'videos.json', 'jobs.json'):
            path = DATA / name
            safe_path(path)
            with path.open(encoding='utf-8') as file:
                if not isinstance(json.load(file), list):
                    raise RuntimeError(f'Format inattendu : {path}')
        empty_json('videos.json')
        empty_json('jobs.json')
        remove_directory(STORAGE)
        remove_directory(BROKER_DATA)
    else:
        remove_directory(DATA)
        remove_directory(STORAGE)
        remove_directory(BROKER_DATA)
    print('Terminé. Redémarrez les services dans l’ordre habituel.')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f'Erreur : {error}')
        raise SystemExit(1)
