"""Builds what the smoke test needs on the device: an offline account and a group it was removed from."""
import base64
import hashlib
import os
import sqlite3
import struct
import sys
import time

USER_ID = 777000123
KICKED = 1500000001
LEFT = 1500000002
REJOINED = 1500000003


def i32(v):
    return struct.pack('<I', v & 0xffffffff)


def i64(v):
    return struct.pack('<q', v)


def string(s):
    raw = s.encode()
    head = bytes([len(raw)]) if len(raw) < 254 else b'\xfe' + struct.pack('<I', len(raw))[:3]
    body = head + raw
    return body + b'\0' * (-len(body) % 4)


def user():
    flags = 1 << 0 | 1 << 1 | 1 << 4 | 1 << 10
    return i32(0xB1B8CC83) + i32(flags) + i32(0) + i64(USER_ID) + i64(1) + string('Smoke') + string('999660000')


def prefs(path):
    with open(path, 'w') as f:
        f.write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
                '    <string name="user">%s</string>\n' % base64.b64encode(user()).decode()
                + '    <int name="loginTime" value="%d" />\n' % int(time.time())
                + '    <int name="selectedAccount" value="0" />\n</map>\n')


def chat(chat_id, title):
    return i32(0x17d493d5) + i32(1 << 8) + i64(chat_id) + i64(1) + string(title)


def member_chat(chat_id, title):
    return i32(0x41cbf256) + i32(0) + i64(chat_id) + string(title) + i32(0x37c1011c) + i32(3) + i32(1) + i32(1)


def message(chat_id, mid, date, text):
    peer = i32(0x36c6019a if chat_id == REJOINED else 0xa2a5371e) + i64(chat_id)
    sender = i32(0x59511722) + i64(USER_ID)
    return i32(0x7600b9d3) + i32(1 << 8) + i32(0) + i32(mid) + sender + peer + i32(date) + string(text)


def database(path):
    db = sqlite3.connect(path)
    now = int(time.time())
    db.execute('REPLACE INTO users VALUES(?,?,?,?)', (USER_ID, 'smoke;;;', 0, user()))
    for chat_id, title in ((KICKED, 'Kicked group'), (LEFT, 'Left group'), (REJOINED, 'Rejoined group')):
        db.execute('REPLACE INTO chats VALUES(?,?,?)', (chat_id, title.lower(), member_chat(chat_id, title) if chat_id == REJOINED else chat(chat_id, title)))
        for mid in range(1, 61):
            if chat_id == REJOINED and 20 <= mid < 40:
                continue  # written while not a member
            date = now - 86400 + mid * 60
            db.execute('REPLACE INTO messages_v2 VALUES(' + ','.join('?' * 20) + ')',
                       (mid, -chat_id, 3, 0, date, message(chat_id, mid, date, 'kept message %d' % mid),
                        0, 0, -1, None, 0, 0, 0, None, 0, chat_id, 0, None, None, 0))
        # "start = 1" marks the end of the history, as the app does once the server refuses the chat
        db.execute('REPLACE INTO messages_holes VALUES(?,?,?)', (-chat_id, 1, 1))
        db.execute('REPLACE INTO dialogs VALUES(' + ','.join('?' * 18) + ')',
                   (-chat_id, now - 86400 + 3600, 0, 60, 60, 60, 0, 0, 1, 0, 0, 0, 0, None, 0, None, 0, 0))
    db.commit()
    print('dialogs in database:', db.execute('SELECT did, last_mid FROM dialogs').fetchall())
    db.close()


def kept(path):
    ids = ''.join('<string>%d</string>' % -c for c in (KICKED, LEFT))
    opened = ids + '<string>%d</string>' % -REJOINED
    with open(path, 'w') as f:
        f.write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
                '    <set name="kept_%d">%s</set>\n    <set name="opened_%d">%s</set>\n</map>\n' % (USER_ID, ids, USER_ID, opened))


def network(path):
    """tgnet.dat with a random key. Without one the app logs the account out before showing anything."""
    yes, no = i32(0x997275b5), i32(0xbc799737)
    key = os.urandom(256)
    key_id = hashlib.sha1(key).digest()[-8:]
    datacenter = (i32(13) + i32(2) + i32(0) + i32(0)
                  + i32(1) + string('149.154.167.50') + i32(443) + i32(0) + string('')
                  + i32(0) + i32(0) + i32(0) + no
                  + i32(256) + key + key_id + (i32(0) + i64(0)) * 2 + i32(1) + i32(0) + i32(0))
    data = (i32(5) + no + no + string('en') + yes + i32(2) + i32(0) + i32(int(time.time())) + i64(1) + no
            + i32(int(time.time())) + i32(0) + i32(1) + datacenter)
    with open(path, 'wb') as f:
        f.write(i32(len(data)) + data + b'\0' * 4)


def holes(path):
    db = sqlite3.connect(path)
    print('to download again:', db.execute('SELECT start, end FROM messages_holes WHERE uid = ?', (-REJOINED,)).fetchall())
    db.close()


def deleted(path):
    """Messages that others deleted, as the app keeps them."""
    db = sqlite3.connect(path)
    columns = db.execute('PRAGMA table_info(deletedmessage)').fetchall()
    now = int(time.time())
    for mid, chat_id, text in ((61, KICKED, 'deleted by somebody'), (62, KICKED, 'deleted later'), (61, LEFT, 'deleted elsewhere')):
        row = {'userId': USER_ID, 'dialogId': -chat_id, 'peerId': -chat_id, 'fromId': USER_ID, 'messageId': mid,
               'date': now - 3600 + mid, 'entityCreateDate': now - 600 + mid, 'text': text}
        names, values = [], []
        for _, name, kind, required, _, key in columns:
            if key:
                continue
            names.append(name)
            values.append(row.get(name, 0 if required and 'INT' in kind else None))
        db.execute('INSERT INTO deletedmessage(%s) VALUES(%s)' % (','.join(names), ','.join('?' * len(names))), values)
    db.commit()
    print('deleted messages:', db.execute('SELECT count(*) FROM deletedmessage').fetchone()[0])
    db.close()


def downgrade(path):
    """Turns the database into one of VortexGram 13.1.1, to test updating from it."""
    db = sqlite3.connect(path)
    for table in ('dialog_filter_neko', 'dialog_filter_cache', 'news_feed_messages', 'news_feed_state',
                  'onchain_offer_intents', 'widget_heights', 'widget_state', 'dialog_filter'):
        db.execute('DROP TABLE IF EXISTS ' + table)
    for index in ('folder_pinned_date_idx_dialogs', 'folder_users_date_idx_dialogs', 'stickersets2_short_name',
                  'uid_type_date_mid_idx_media_topics_v2', 'unread_idx_messages_topics', 'unread_idx_messages_v2',
                  'unsent_idx_messages_v2'):
        db.execute('DROP INDEX IF EXISTS ' + index)
    db.execute('CREATE TABLE dialog_filter(id INTEGER PRIMARY KEY, ord INTEGER, unread_count INTEGER, flags INTEGER,'
               ' title TEXT, color INTEGER DEFAULT -1, entities BLOB, noanimate INTEGER)')
    db.execute("INSERT INTO dialog_filter VALUES(2, 1, 0, 4, 'OldFolder', -1, NULL, 0)")
    db.execute('PRAGMA user_version = 179')
    db.commit()
    db.close()


def folders(path):
    db = sqlite3.connect(path)
    print('version', db.execute('PRAGMA user_version').fetchone()[0], 'folders',
          [r[0] for r in db.execute('SELECT title FROM dialog_filter_neko ORDER BY ord')])
    db.close()


if sys.argv[1] == 'downgrade':
    downgrade(sys.argv[2])
elif sys.argv[1] == 'holes':
    holes(sys.argv[2])
elif sys.argv[1] == 'deleted':
    deleted(sys.argv[2])
elif sys.argv[1] == 'folders':
    folders(sys.argv[2])
elif sys.argv[1] == 'network':
    network(sys.argv[2])
elif sys.argv[1] == 'kept':
    kept(sys.argv[2])
elif sys.argv[1] == 'prefs':
    prefs(sys.argv[2])
else:
    database(sys.argv[2])
