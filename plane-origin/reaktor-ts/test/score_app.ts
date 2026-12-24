import { Struct, type i32, type i64 } from "../packages/struct/src/index.ts";
import { Service, TcpRffiClient, TcpRffiServer } from "../packages/ffi/src/node.ts";

export enum ScoreTier {
  BRONZE = 0,
  SILVER = 1,
  GOLD = 2,
}

// Plain interface NOT extending Struct directly — pulled in via transitive closure!
export interface ScoreTag {
  key: string;
  priority: i32;
}

export interface ScoreReq extends Struct {
  userId: i64;
  weight: number;
  label: string;
  count: i32;
  tags: string[];
  primaryTag?: ScoreTag;
  scoresByRegion: Record<string, number>;
  tier: ScoreTier;
}

export interface ScoreResp extends Struct {
  score: number;
  tag: string;
  accepted: boolean;
}

export interface ScoreService extends Service<"demo.score", 1> {
  evaluate(req: ScoreReq): Promise<ScoreResp>;
}

// Schema-less proxy service using bare `Struct` directly — no separate DynamicStruct type!
export interface DynamicScoreProxy extends Service<"demo.score", 1> {
  evaluate(req: Struct): Promise<Struct>;
}

export async function callScoreServerDynamic(host: string, port: number, rawReqBytes: Uint8Array): Promise<string> {
  const transport = await TcpRffiClient.connect(host, port);
  try {
    const client = Service.client<DynamicScoreProxy>(transport);
    const resp = await client.evaluate(Struct.open(rawReqBytes));
    return Struct.open(Struct.encode(resp)).toJson();
  } finally {
    transport.close();
  }
}

export function getScoreReqCodec() {
  return Struct.codec<ScoreReq>();
}

export function getScoreRespCodec() {
  return Struct.codec<ScoreResp>();
}

export function sampleScoreReq(): ScoreReq {
  return {
    userId: 42n as i64,
    weight: 1.5,
    label: "checkout-flow-long-string",
    count: 10 as i32,
    tags: ["fast", "verified", "multi-word-tag-string"],
    primaryTag: { key: "region", priority: 7 as i32 },
    scoresByRegion: { in: 100.0, us: 99.5 },
    tier: ScoreTier.GOLD,
  };
}

export function roundTripScoreReq(req: ScoreReq): { bytes: Uint8Array; decoded: ScoreReq; dynamicJson: string } {
  const bytes = Struct.encode(req);
  const dyn = Struct.open(bytes);
  const decoded = Struct.decode<ScoreReq>(dyn);
  return { bytes, decoded, dynamicJson: dyn.toJson() };
}

export async function callScoreServer(host: string, port: number, req: ScoreReq): Promise<ScoreResp> {
  const transport = await TcpRffiClient.connect(host, port);
  try {
    const client = Service.client<ScoreService>(transport);
    return await client.evaluate(req);
  } finally {
    transport.close();
  }
}

export async function startTsScoreServer(port = 0): Promise<TcpRffiServer> {
  const handlers = Service.server<ScoreService>({
    async evaluate(req: ScoreReq): Promise<ScoreResp> {
      const bonus = req.primaryTag ? req.primaryTag.priority : 0;
      let regional = 0;
      for (const v of Object.values(req.scoresByRegion)) regional += v;
      return {
        score: req.weight * req.count + bonus + regional * 0.01,
        tag: `ts:${req.label}`,
        accepted: req.tier !== ScoreTier.BRONZE && req.count > 0,
      };
    },
  });
  const srv = new TcpRffiServer(handlers);
  await srv.listen(port);
  return srv;
}
