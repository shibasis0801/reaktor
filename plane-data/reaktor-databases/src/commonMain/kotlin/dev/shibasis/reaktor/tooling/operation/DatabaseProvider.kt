package dev.shibasis.reaktor.tooling.operation

import kotlinx.serialization.Serializable

@Serializable
enum class DatabaseProvider { Postgres, Memgraph, ClickHouse, PubSub, D1, SQLite }

@Serializable
enum class DatabaseResultFormat { Csv, QueryReceipt }
