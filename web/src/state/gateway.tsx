// One shared /ws gateway for the whole panel, created after login. Pages
// subscribe with `useBusEvents(filter)`; the chat plane binds its key
// channel through `enableChat` when the chat page asks for it.

import React, { createContext, useContext, useEffect, useRef, useState } from "react";
import { EventGateway, type BusEvent, type BusListener } from "../lib/ws";
import { ChatChannel } from "../lib/crypto";
import { setChatChannel } from "../api/chat";
import { useSession } from "./session";

const GatewayContext = createContext<EventGateway | null>(null);

export function GatewayProvider({ children }: { children: React.ReactNode }) {
  const { username } = useSession();
  const gatewayRef = useRef<EventGateway | null>(null);
  const [gateway, setGateway] = useState<EventGateway | null>(null);

  useEffect(() => {
    if (!username) {
      gatewayRef.current?.close();
      gatewayRef.current = null;
      setGateway(null);
      setChatChannel(null);
      return;
    }
    const bus = new EventGateway();
    bus.connect();
    gatewayRef.current = bus;
    setGateway(bus);
    return () => {
      bus.close();
      if (gatewayRef.current === bus) {
        gatewayRef.current = null;
      }
    };
  }, [username]);

  return <GatewayContext.Provider value={gateway}>{children}</GatewayContext.Provider>;
}

export function useGateway(): EventGateway | null {
  return useContext(GatewayContext);
}

/// Live bus events, delivered through a stable listener. The handler is kept
/// in a ref, so closing over page state never re-subscribes the socket.
export function useBusEvents(handler: BusListener): void {
  const gateway = useContext(GatewayContext);
  const savedHandler = useRef(handler);
  savedHandler.current = handler;
  useEffect(() => {
    if (!gateway) return;
    return gateway.on((event) => savedHandler.current(event));
  }, [gateway]);
}

/// Binds the chat key channel on demand (the chat page). Idempotent.
export async function enableChatPlane(gateway: EventGateway): Promise<void> {
  await gateway.enableChat(async () => {
    const channel = await ChatChannel.open();
    setChatChannel(channel);
    return channel;
  });
}
