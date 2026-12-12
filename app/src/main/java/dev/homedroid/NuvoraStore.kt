package dev.homedroid

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Uma linha devolvida por [NuvoraStore.query]: coluna -> valor (`null`, `Long`, `Double`, `String` ou `ByteArray`). */
typealias NuvoraRow = Map<String, Any?>

/**
 * O banco SQLite do Nuvora (módulo M1 da Fase 2).
 *
 * Abre o banco uma única vez e mantém a conexão aberta enquanto o `Dashboard`
 * vive — o Nuvora tem escrita concorrente de uploads e sessões, então o modelo
 * é uma conexão única com `synchronized` + WAL, e não abrir/fechar por
 * requisição como o [Databases] faz. Fecha em `Dashboard.stop()`, ao lado de
 * `databases.close()`.
 *
 * O arquivo vive em `File(paths.root, "nuvora/nuvora.sqlite")`, dentro de
 * `ctx.filesDir` (privado do app, sobrevive a updates, não é apagado por
 * limpeza de cache). Ele fica **fora de qualquer `FileRoot`**: o FileBrowser
 * nunca lista `paths.root/nuvora`, então usuários, sessões e convites nunca
 * aparecem na navegação de arquivos.
 *
 * Abertura segue o precedente de [Databases]: `NO_LOCALIZED_COLLATORS`,
 * `KEEP_FILES` (o handler de erro padrão do Android apagaria um banco que ele
 * julgasse corrompido) e WAL. Migrações versionadas por `PRAGMA user_version`
 * (começa em 1); cada versão futura ganha um passo em [migrate].
 *
 * Toda escrita usa bind, nunca concatenação de valores na SQL — o padrão de
 * `Databases.bind()` e `DbValues.param()`. Os métodos são genéricos de
 * propósito: os módulos M2–M8 constroem suas consultas por cima deles.
 */
class NuvoraStore(private val dbFile: File) {
    /** Abre o banco no lugar desenhado: `File(paths.root, "nuvora/nuvora.sqlite")`. */
    constructor(paths: Paths) : this(File(File(paths.root, "nuvora"), "nuvora.sqlite"))

    private var db: SQLiteDatabase? = null

    init {
        dbFile.parentFile?.mkdirs()
        val opened = SQLiteDatabase.openDatabase(
            dbFile.path, null,
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.OPEN_READWRITE or
                SQLiteDatabase.NO_LOCALIZED_COLLATORS or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
            KEEP_FILES,
        )
        db = opened
        // O pragma de chaves estrangeiras vale por conexão: reativar a cada abertura.
        opened.execSQL("PRAGMA foreign_keys=ON")
        opened.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        migrate(opened)
    }

    /**
     * Roda [block] dentro de uma transação na conexão única. O bloco recebe o
     * próprio store, então pode chamar [query], [exec] e [insert] normalmente:
     * os métodos são reentrantes na mesma thread. Se o bloco lançar, a
     * transação desfaz tudo; só confirma quando o bloco retorna sem erro.
     * Transações aninhadas seguem o contador do SQLite.
     */
    @Synchronized
    fun <T> tx(block: (NuvoraStore) -> T): T {
        val db = requireOpen()
        db.beginTransaction()
        try {
            val result = block(this)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Uma consulta de leitura com bind tipado. Devolve as linhas como mapas
     * coluna -> valor; coluna sem valor vira `null`. A SQL vem do chamador e
     * os valores só entram por `?` — nunca interpolar valores na string.
     */
    @Synchronized
    fun query(sql: String, vararg args: Any?): List<NuvoraRow> {
        val db = requireOpen()
        cursor(db, sql, args.toList()).use { c ->
            val names = c.columnNames
            return buildList {
                while (c.moveToNext()) {
                    val row = LinkedHashMap<String, Any?>(names.size)
                    for (i in names.indices) row[names[i]] = cell(c, i)
                    add(row)
                }
            }
        }
    }

    /**
     * Um escalar de uma consulta que devolve uma única linha e coluna
     * (contagens, `used_bytes`, `PRAGMA user_version`…), ou `null` quando a
     * consulta não devolve linha nenhuma ou o valor é NULL.
     */
    @Synchronized
    fun scalarLong(sql: String, vararg args: Any?): Long? {
        val db = requireOpen()
        cursor(db, sql, args.toList()).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return null
            return c.getLong(0)
        }
    }

    /** Um `INSERT`/`UPDATE`/`DELETE` com bind tipado; devolve as linhas afetadas. */
    @Synchronized
    fun exec(sql: String, vararg args: Any?): Int {
        val db = requireOpen()
        return db.compileStatement(sql).use { st -> bind(st, args.toList()); st.executeUpdateDelete() }
    }

    /** Um `INSERT` com bind tipado; devolve o `rowid` da linha inserida. */
    @Synchronized
    fun insert(sql: String, vararg args: Any?): Long {
        val db = requireOpen()
        return db.compileStatement(sql).use { st -> bind(st, args.toList()); st.executeInsert() }
    }

    /** A versão do esquema aplicada (`PRAGMA user_version`). */
    @Synchronized
    fun schemaVersion(): Int {
        val db = requireOpen()
        return db.compileStatement("PRAGMA user_version").simpleQueryForLong().toInt()
    }

    /**
     * Backup consistente do banco em [dest]: descarrega o WAL para o arquivo
     * principal com `wal_checkpoint(TRUNCATE)` e só então copia o `.db`.
     * Copiar o arquivo com o WAL aberto, sem checkpoint, entregaria um backup
     * incompleto. Roda sob o mesmo lock das escritas, então nenhuma escrita
     * se mistura com a cópia. O destino é criado (com os pais) se preciso e
     * substituído se já existir.
     */
    @Synchronized
    fun checkpointAndCopy(dest: File) {
        val db = requireOpen()
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        dest.parentFile?.mkdirs()
        Files.copy(dbFile.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Fecha a conexão única. Chamar de novo depois de fechado é seguro. */
    @Synchronized
    fun close() {
        db?.close()
        db = null
    }

    /** `true` enquanto a conexão está aberta. */
    @Synchronized
    fun isOpen(): Boolean = db != null

    private fun requireOpen(): SQLiteDatabase =
        db ?: throw IllegalStateException("O NuvoraStore está fechado")

    /** Uma consulta com bind tipado (`rawQuery` só binda strings), como em [Databases]. */
    private fun cursor(db: SQLiteDatabase, sql: String, args: List<Any?>): Cursor =
        db.rawQueryWithFactory(
            { _, driver, table, query -> bind(query, args); SQLiteCursor(driver, table, query) },
            sql, null, "",
        )

    private fun bind(p: SQLiteProgram, args: List<Any?>) = args.forEachIndexed { i, v ->
        when (v) {
            null -> p.bindNull(i + 1)
            is Long -> p.bindLong(i + 1, v)
            is Int, is Short, is Byte -> p.bindLong(i + 1, (v as Number).toLong())
            is Boolean -> p.bindLong(i + 1, if (v) 1L else 0L)
            is Double, is Float -> p.bindDouble(i + 1, (v as Number).toDouble())
            is ByteArray -> p.bindBlob(i + 1, v)
            else -> p.bindString(i + 1, v.toString())
        }
    }

    private fun cell(c: Cursor, i: Int): Any? = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        Cursor.FIELD_TYPE_STRING -> c.getString(i)
        else -> c.getBlob(i)
    }

    /** Aplica as migrações pendentes, em ordem, dentro de uma transação. */
    private fun migrate(db: SQLiteDatabase) {
        val version = db.compileStatement("PRAGMA user_version").simpleQueryForLong().toInt()
        require(version <= SCHEMA_VERSION) { "O banco de dados do Nuvora é mais novo que este app (versão $version)" }
        if (version == SCHEMA_VERSION) return
        db.beginTransaction()
        try {
            when (version) {
                0 -> createV1(db)
                // Versões futuras: 1 -> migrateV1toV2(db) etc., um passo por versão.
            }
            db.execSQL("PRAGMA user_version = $SCHEMA_VERSION")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createV1(db: SQLiteDatabase) {
        for (stmt in SCHEMA_V1.split(";").map { it.trim() }.filter { it.isNotEmpty() }) db.execSQL(stmt)
    }

    companion object {
        /** Versão atual do esquema; `PRAGMA user_version` do banco aberto. */
        const val SCHEMA_VERSION = 1

        /** O handler de erro do [Databases]: nunca apaga o arquivo em caso de corrupção. */
        private val KEEP_FILES = DatabaseErrorHandler { }

        /**
         * Esquema v1, exatamente como desenhado na §2a do desenho da Fase 2:
         * `users`, `invites`, `sessions`, `files`, `albums`, `album_files`,
         * `shares`, `uploads`, `audit` e `meta`, com `created_at`/`updated_at`
         * em epoch ms. Nenhuma instrução contém `;` dentro de literal, então
         * [createV1] pode separar as instruções por `;`.
         */
        const val SCHEMA_V1 = """
            CREATE TABLE IF NOT EXISTS users(
              id TEXT PRIMARY KEY,
              email TEXT NOT NULL UNIQUE,
              name TEXT NOT NULL,
              role TEXT NOT NULL CHECK(role IN ('admin','member')),
              password_hash TEXT NOT NULL,
              quota_bytes INTEGER NOT NULL DEFAULT 0,
              used_bytes INTEGER NOT NULL DEFAULT 0,
              created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
              disabled INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS invites(
              id TEXT PRIMARY KEY,
              email TEXT NOT NULL,
              role TEXT NOT NULL DEFAULT 'member',
              token_hash TEXT NOT NULL,
              expires_at INTEGER NOT NULL,
              used_at INTEGER, created_by TEXT NOT NULL REFERENCES users(id)
            );
            CREATE TABLE IF NOT EXISTS sessions(
              id TEXT PRIMARY KEY,
              user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
              token_hash TEXT NOT NULL,
              created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
              last_seen_at INTEGER NOT NULL, ip TEXT, user_agent TEXT,
              revoked INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_sessions_user_expires ON sessions(user_id, expires_at);
            CREATE INDEX IF NOT EXISTS idx_invites_token_hash ON invites(token_hash);
            CREATE INDEX IF NOT EXISTS idx_users_email ON users(email);
            CREATE TABLE IF NOT EXISTS files(
              id TEXT PRIMARY KEY,
              owner_id TEXT NOT NULL REFERENCES users(id),
              parent_id TEXT REFERENCES files(id),
              name TEXT NOT NULL,
              kind TEXT NOT NULL CHECK(kind IN ('file','folder')),
              sha256 TEXT,
              size_bytes INTEGER NOT NULL DEFAULT 0,
              mime TEXT, width INTEGER, height INTEGER, duration_ms INTEGER,
              exif_json TEXT,
              storage_path TEXT NOT NULL,
              trashed_at INTEGER,
              created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
              UNIQUE(owner_id, parent_id, name)
            );
            CREATE INDEX IF NOT EXISTS idx_files_owner_parent ON files(owner_id, parent_id);
            CREATE INDEX IF NOT EXISTS idx_files_owner_sha256 ON files(owner_id, sha256);
            CREATE INDEX IF NOT EXISTS idx_files_trashed_at ON files(trashed_at);
            CREATE TABLE IF NOT EXISTS albums(
              id TEXT PRIMARY KEY,
              owner_id TEXT NOT NULL REFERENCES users(id),
              name TEXT NOT NULL, cover_file_id TEXT REFERENCES files(id),
              created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS album_files(
              album_id TEXT REFERENCES albums(id) ON DELETE CASCADE,
              file_id TEXT REFERENCES files(id) ON DELETE CASCADE,
              position INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(album_id, file_id)
            );
            CREATE TABLE IF NOT EXISTS shares(
              id TEXT PRIMARY KEY,
              file_id TEXT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
              shared_with TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
              permission TEXT NOT NULL CHECK(permission IN ('view','download')),
              created_by TEXT NOT NULL REFERENCES users(id), created_at INTEGER NOT NULL,
              UNIQUE(file_id, shared_with)
            );
            CREATE TABLE IF NOT EXISTS uploads(
              id TEXT PRIMARY KEY,
              owner_id TEXT NOT NULL REFERENCES users(id),
              filename TEXT NOT NULL, parent_id TEXT REFERENCES files(id),
              total_bytes INTEGER NOT NULL, offset INTEGER NOT NULL DEFAULT 0,
              sha256_expected TEXT,
              temp_path TEXT NOT NULL,
              status TEXT NOT NULL CHECK(status IN ('active','complete','aborted','expired')) DEFAULT 'active',
              created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, expires_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS audit(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id TEXT, action TEXT NOT NULL,
              target_type TEXT, target_id TEXT, detail TEXT,
              ip TEXT, created_at INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_audit_created_at ON audit(created_at);
            CREATE INDEX IF NOT EXISTS idx_audit_user_created_at ON audit(user_id, created_at);
            CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
        """
    }
}
