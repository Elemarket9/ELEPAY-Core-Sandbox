import React, { useEffect, useMemo, useRef, useState } from "react";
import {
  ActivityIndicator,
  Alert,
  KeyboardAvoidingView,
  Platform,
  Pressable,
  RefreshControl,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
} from "react-native";
import { SafeAreaProvider, SafeAreaView } from "react-native-safe-area-context";
import * as SecureStore from "expo-secure-store";
import { StatusBar } from "expo-status-bar";
import {
  ApiError,
  colors,
  defaultServerUrl,
  ElepayClient,
  formatMoney,
  getMobileConfig,
  isDevSignInEnabled,
  isWaiterRole,
  MerchantView,
  newKey,
  normalizeBaseUrl,
  pendingSignInCodes,
  pendingSignInNotice,
  radius,
  serverUrlProblem,
  spacing,
  unverifiedCodes,
} from "@elepay/mobile-core";
import {
  ColleagueOrder,
  GuestRequest,
  WAITER_COURSES,
  WaiterCourse,
  WaiterDraft,
  WaiterLine,
  WaiterOrder,
  WaiterTable,
  buildWaiterSubmission,
  canAddToTable,
  canSelectTable,
  formatTableButtonLabel,
  isOrderModifiableStatus,
  isTerminalWaiterSubmitError,
  normalizeStoredDraft,
  tablesNoLongerMine,
} from "./src/waiterOrderHelpers";

type Table = WaiterTable;
type Menu = { variantId: string; name: string; category: string | null; pricePesewas: number };
type Line = WaiterLine;
type Order = WaiterOrder;
type Draft = WaiterDraft;

const SESSION = "elepay_waiter_session";
const PENDING = "elepay_waiter_pending";
const message = (error: unknown) => (error instanceof Error ? error.message : String(error));

function ActionButton({
  label,
  onPress,
  disabled = false,
  variant = "primary",
  compact = false,
}: {
  label: string;
  onPress: () => void;
  disabled?: boolean;
  variant?: "primary" | "secondary" | "danger";
  compact?: boolean;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      disabled={disabled}
      onPress={onPress}
      style={[
        s.button,
        variant === "secondary" && s.buttonSecondary,
        variant === "danger" && s.buttonDanger,
        compact && s.buttonCompact,
        disabled && s.disabled,
      ]}
    >
      <Text
        style={[
          s.buttonText,
          variant === "secondary" && s.buttonTextSecondary,
          variant === "danger" && s.buttonTextDanger,
          compact && s.buttonTextCompact,
        ]}
      >
        {label}
      </Text>
    </Pressable>
  );
}

function StatusBadge({ label, tone }: { label: string; tone: "ok" | "warn" | "info" | "neutral" }) {
  const palette =
    tone === "ok"
      ? { bg: colors.okBg, fg: colors.ok, border: colors.okBorder }
      : tone === "warn"
        ? { bg: colors.warnBg, fg: colors.warn, border: colors.warnBorder }
        : tone === "info"
          ? { bg: colors.infoBg, fg: colors.info, border: colors.infoBorder }
          : { bg: colors.surfaceAlt, fg: colors.muted, border: colors.line };
  return (
    <View style={[s.badge, { backgroundColor: palette.bg, borderColor: palette.border }]}>
      <Text style={[s.badgeText, { color: palette.fg }]}>{label}</Text>
    </View>
  );
}

function kitchenTone(status: string): "ok" | "warn" | "info" | "neutral" {
  const u = status.toUpperCase();
  if (u === "READY" || u === "SERVED") return "ok";
  if (u === "PREPARING") return "warn";
  if (u === "NEW") return "info";
  return "neutral";
}

function Waiter({
  client,
  merchant,
  logout,
}: {
  client: ElepayClient;
  merchant: MerchantView;
  logout: () => void;
}) {
  const prefix = "/v1/restaurant/waiter/" + merchant.id;
  const [tables, setTables] = useState<Table[]>([]);
  const [menu, setMenu] = useState<Menu[]>([]);
  const [orders, setOrders] = useState<Order[]>([]);
  const [others, setOthers] = useState<ColleagueOrder[]>([]);
  const [guests, setGuests] = useState<GuestRequest[]>([]);
  const asked = useRef(new Set<string>());
  const known = useRef(new Map<string, string>());
  const [table, setTable] = useState("");
  const [lines, setLines] = useState<Line[]>([]);
  const [notes, setNotes] = useState("");
  const [search, setSearch] = useState("");
  const [selectedCategory, setSelectedCategory] = useState("ALL");
  const [pending, setPending] = useState<Draft | null>(null);
  const [booted, setBooted] = useState(false);
  const [storageBlocked, setStorageBlocked] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [tab, setTab] = useState<"order" | "track">("order");
  const sending = useRef(false);
  const ready = useRef(new Set<string>());
  const refreshFnRef = useRef<() => Promise<void>>(async () => {});

  useEffect(() => {
    let alive = true;
    SecureStore.getItemAsync(PENDING)
      .then((raw) => {
        if (!alive || !raw) return;
        const draft = normalizeStoredDraft(JSON.parse(raw) as Draft);
        if (draft.merchant !== merchant.id) {
          throw new Error("Another restaurant has an unresolved order on this device.");
        }
        setPending(draft);
        setTable(draft.tableId);
        setLines(draft.items);
        setNotes(draft.notes);
      })
      .catch((e) => {
        if (alive) {
          setStorageBlocked(true);
          setError(message(e));
        }
      })
      .finally(() => {
        if (alive) setBooted(true);
      });
    return () => {
      alive = false;
    };
  }, [merchant.id]);

  useEffect(() => {
    let alive = true;
    let inFlight = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const clearTimer = () => {
      if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
      }
    };
    const scheduleNext = () => {
      if (!alive) return;
      clearTimer();
      timer = setTimeout(() => void refresh(false), getMobileConfig().waiterPollIntervalMs);
    };
    async function refresh(manual = false) {
      if (!alive || inFlight) return;
      inFlight = true;
      clearTimer();
      if (manual) setRefreshing(true);
      try {
        const [tRes, mRes, oRes, cRes, gRes] = await Promise.allSettled([
          client.call<Table[]>(prefix + "/tables"),
          client.call<Menu[]>(prefix + "/menu"),
          client.call<Order[]>(prefix + "/orders"),
          client.call<ColleagueOrder[]>(prefix + "/colleague-orders"),
          client.call<GuestRequest[]>(prefix + "/guest-requests"),
        ]);
        if (!alive) return;
        const errors: string[] = [];
        if (tRes.status === "fulfilled") setTables(tRes.value);
        else errors.push(message(tRes.reason));
        if (mRes.status === "fulfilled") setMenu(mRes.value);
        else errors.push(message(mRes.reason));
        if (oRes.status === "fulfilled") {
          const o = oRes.value;
          setOrders(o);
          const gone = tablesNoLongerMine(known.current, o);
          known.current = new Map(o.map((x) => [x.orderId, x.tableNumber]));
          if (gone.length) {
            setNotice(
              "No longer yours: " +
                gone.map((x) => "Table " + x).join(", ") +
                ". The kitchen cancelled the order, or it was moved or taken over.",
            );
          }
          const now = new Set(o.filter((x) => x.kitchenStatus === "READY").map((x) => x.orderId));
          const newlyReady = o.filter((x) => now.has(x.orderId) && !ready.current.has(x.orderId));
          ready.current = now;
          if (newlyReady.length) {
            setNotice("Food ready: " + newlyReady.map((x) => "Table " + x.tableNumber).join(", "));
          }
        } else {
          errors.push(message(oRes.reason));
        }
        if (cRes.status === "fulfilled") setOthers(cRes.value);
        else errors.push(message(cRes.reason));
        if (gRes.status === "fulfilled") {
          const g = gRes.value;
          setGuests(g);
          const fresh = g.filter((x) => !asked.current.has(x.id));
          asked.current = new Set(g.map((x) => x.id));
          if (fresh.length) {
            setNotice("Guests want to order: " + fresh.map((x) => "Table " + x.tableNumber).join(", "));
          }
        } else {
          errors.push(message(gRes.reason));
        }
        setError(errors.length ? errors[0] : "");
      } finally {
        inFlight = false;
        if (manual && alive) setRefreshing(false);
        scheduleNext();
      }
    }
    refreshFnRef.current = () => refresh(true);
    void refresh(false);
    return () => {
      alive = false;
      clearTimer();
      refreshFnRef.current = async () => {};
    };
  }, [client, prefix]);

  const categories = useMemo(
    () => Array.from(new Set(menu.map((m) => m.category).filter((c): c is string => Boolean(c)))).sort(),
    [menu],
  );
  const filteredMenu = useMemo(() => {
    const q = search.trim().toLowerCase();
    return menu.filter((x) => {
      const catOk = selectedCategory === "ALL" || x.category === selectedCategory;
      const qOk = !q || (x.name + " " + (x.category ?? "")).toLowerCase().includes(q);
      return catOk && qOk;
    });
  }, [menu, search, selectedCategory]);

  const selectedTable = useMemo(() => tables.find((t) => t.id === table) ?? null, [tables, table]);
  const activeAddOnOrderId = pending
    ? (pending.orderId ?? null)
    : selectedTable && canAddToTable(selectedTable, orders)
      ? selectedTable.currentOrderId
      : null;

  function confirmSignOut() {
    if (pending) {
      Alert.alert(
        "Pending order on this device",
        "You have an unsent order draft. It will stay saved on this device until you retry or discard it.",
        [
          { text: "Cancel", style: "cancel" },
          { text: "Sign out", style: "destructive", onPress: logout },
        ],
      );
      return;
    }
    logout();
  }

  function change(id: string, delta: number) {
    if (pending || sending.current) return;
    setLines((old) => {
      const found = old.find((x) => x.variantId === id);
      if (!found) {
        return delta > 0 && old.length < 100
          ? [...old, { variantId: id, quantity: 1, notes: "", course: "MAIN" }]
          : old;
      }
      return old
        .map((x) => (x.variantId === id ? { ...x, quantity: Math.min(99, x.quantity + delta) } : x))
        .filter((x) => x.quantity > 0);
    });
  }

  function setLineCourse(id: string, course: WaiterCourse) {
    if (pending || sending.current) return;
    setLines((old) => old.map((x) => (x.variantId === id ? { ...x, course } : x)));
  }

  function startAddItems(order: Order) {
    if (busy || pending) return;
    const match = tables.find((t) => t.currentOrderId === order.orderId);
    if (!match) {
      setError("Table for order " + order.orderNumber + " is not currently available.");
      return;
    }
    setError("");
    setTable(match.id);
    setTab("order");
  }

  async function submit() {
    if (
      sending.current ||
      !booted ||
      storageBlocked ||
      (!pending && (!table || !lines.length || !selectedTable || !canSelectTable(selectedTable, orders)))
    ) {
      return;
    }
    sending.current = true;
    setBusy(true);
    setError("");
    const draft: Draft = pending ?? {
      merchant: merchant.id,
      tableId: table,
      orderId: activeAddOnOrderId,
      items: lines,
      notes,
      key: newKey(),
    };
    const submission = buildWaiterSubmission(prefix, draft);
    try {
      await SecureStore.setItemAsync(PENDING, JSON.stringify(draft));
      setPending(draft);
      const result = await client.call<{ orderNumber: string; totalPesewas: number }>(submission.path, {
        idempotencyKey: submission.idempotencyKey,
        body: submission.body,
      });
      await SecureStore.deleteItemAsync(PENDING);
      setPending(null);
      setLines([]);
      setTable("");
      setNotes("");
      setTab("track");
      setNotice(
        (submission.isAddOn ? "Added to kitchen: " : "Sent to kitchen: ") +
          result.orderNumber +
          " · " +
          formatMoney(result.totalPesewas),
      );
    } catch (e) {
      let cleared = false;
      if (e instanceof ApiError && isTerminalWaiterSubmitError(e.status, e.code)) {
        try {
          await SecureStore.deleteItemAsync(PENDING);
          setPending(null);
          cleared = true;
        } catch (storageError) {
          setError(message(e) + " — also could not clear pending draft: " + message(storageError));
          return;
        }
      }
      setError(
        cleared ? message(e) : message(e) + " — retry the same order or discard pending draft.",
      );
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  async function discardPending() {
    if (sending.current || (!pending && !storageBlocked)) return;
    sending.current = true;
    setBusy(true);
    setError("");
    try {
      await SecureStore.deleteItemAsync(PENDING);
      setPending(null);
      setStorageBlocked(false);
      setNotice("Pending draft cleared.");
    } catch (e) {
      setError(message(e));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  async function action(order: Order, kind: "served" | "bill" | "close-table") {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    setError("");
    try {
      await client.call(prefix + "/orders/" + order.orderId + "/" + kind, {
        method: "POST",
        idempotencyKey: newKey(),
      });
      if (kind === "close-table") known.current.delete(order.orderId);
      setOrders((old) =>
        kind === "close-table"
          ? old.filter((x) => x.orderId !== order.orderId)
          : old.map((x) =>
              x.orderId === order.orderId
                ? { ...x, ...(kind === "served" ? { kitchenStatus: "SERVED" } : { billRequested: true }) }
                : x,
            ),
      );
      setNotice(
        kind === "served"
          ? "Marked served"
          : kind === "bill"
            ? "Bill requested from cashier"
            : "Table closed; ready for cleaning",
      );
    } catch (e) {
      setError(message(e));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  async function answerGuest(guest: GuestRequest, kind: "accept" | "decline") {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    setError("");
    try {
      await client.call(prefix + "/guest-requests/" + guest.id + "/" + kind, { method: "POST" });
      setGuests((old) => old.filter((x) => x.id !== guest.id));
      setNotice(
        "Table " + guest.tableNumber + (kind === "accept" ? ": sent to the kitchen" : ": declined"),
      );
    } catch (e) {
      setError(message(e));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  async function takeOver(order: ColleagueOrder) {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    setError("");
    try {
      await client.call(prefix + "/orders/" + order.orderId + "/take-over", { method: "POST" });
      setOthers((old) => old.filter((x) => x.orderId !== order.orderId));
      setNotice("Table " + order.tableNumber + " is now yours");
    } catch (e) {
      setError(message(e));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  }

  function confirmTakeOver(order: ColleagueOrder) {
    Alert.alert(
      "Take over table " + order.tableNumber + "?",
      "It moves from " + (order.takenBy ?? "your colleague") + " to you.",
      [
        { text: "Cancel", style: "cancel" },
        { text: "Take over", onPress: () => void takeOver(order) },
      ],
    );
  }

  const total = lines.reduce(
    (sum, line) => sum + (menu.find((x) => x.variantId === line.variantId)?.pricePesewas ?? 0) * line.quantity,
    0,
  );
  const itemCount = lines.reduce((sum, line) => sum + line.quantity, 0);
  const attentionCount = orders.filter((o) => o.kitchenStatus === "READY").length + guests.length;

  return (
    <SafeAreaView style={s.rootDark}>
      <StatusBar style="light" />
      <View style={s.header}>
        <View style={{ flex: 1 }}>
          <View style={s.brandLine}>
            <Text style={s.headerBrand}>ELEPAY WAITER</Text>
            <View style={s.rolePill}>
              <Text style={s.rolePillText}>TABLE SERVICE</Text>
            </View>
          </View>
          <Text style={s.headerName} numberOfLines={1}>
            {merchant.tradingName}
          </Text>
        </View>
        <Pressable style={s.signOutBtn} disabled={busy} onPress={confirmSignOut}>
          <Text style={s.signOutText}>Sign out</Text>
        </Pressable>
      </View>

      {!!error && (
        <View style={s.errorBanner}>
          <Text accessibilityRole="alert" style={s.errorBannerText}>
            {error}
          </Text>
        </View>
      )}
      {!!notice && (
        <Pressable style={s.noticeBanner} onPress={() => setNotice("")}>
          <Text accessibilityRole="alert" style={s.noticeBannerText}>
            {notice}
          </Text>
        </Pressable>
      )}

      <ScrollView
        style={s.body}
        contentContainerStyle={s.content}
        keyboardShouldPersistTaps="handled"
        refreshControl={
          <RefreshControl
            refreshing={refreshing}
            onRefresh={() => void refreshFnRef.current()}
            tintColor={colors.green}
          />
        }
      >
        {tab === "order" ? (
          <>
            <View style={s.sectionCard}>
              <View style={s.sectionHead}>
                <Text style={s.sectionTitle}>1. Choose a table</Text>
                {selectedTable && (
                  <StatusBadge label={`Selected: T${selectedTable.tableNumber}`} tone="ok" />
                )}
              </View>
              {!tables.length ? (
                <Text style={s.mutedText}>
                  No tables are assigned to your branch yet. Ask your manager to assign tables in Restaurant Manager → Setup.
                </Text>
              ) : (
                <View style={s.tableGrid}>
                  {tables.map((t) => {
                    const selectable = !busy && !pending && canSelectTable(t, orders);
                    const active = table === t.id;
                    const isMine = canAddToTable(t, orders);
                    return (
                      <Pressable
                        key={t.id}
                        accessibilityRole="button"
                        accessibilityLabel={formatTableButtonLabel(t, table, orders)}
                        disabled={!selectable}
                        onPress={() => setTable(t.id)}
                        style={[
                          s.tableTile,
                          active && s.tableTileActive,
                          !selectable && s.tableTileDisabled,
                        ]}
                      >
                        <Text style={[s.tableNum, active && s.tableNumActive]}>
                          {active ? "✓ " : ""}Table {t.tableNumber}
                        </Text>
                        <Text style={[s.tableMeta, active && s.tableMetaActive]}>
                          {isMine ? "Add items" : t.status} · {t.capacity} seats
                        </Text>
                      </Pressable>
                    );
                  })}
                </View>
              )}
              {!!activeAddOnOrderId && (
                <View style={s.infoStrip}>
                  <Text style={s.infoStripText}>
                    Adding items to {selectedTable ? "Table " + selectedTable.tableNumber : "existing order"} (new kitchen round)
                  </Text>
                </View>
              )}
            </View>

            <View style={s.sectionCard}>
              <Text style={s.sectionTitle}>2. Menu</Text>
              <TextInput
                accessibilityLabel="Search menu"
                style={s.input}
                value={search}
                onChangeText={setSearch}
                placeholder="Search dishes or drinks…"
                placeholderTextColor={colors.subtle}
              />
              {categories.length > 0 && (
                <ScrollView
                  horizontal
                  showsHorizontalScrollIndicator={false}
                  contentContainerStyle={s.chipRow}
                >
                  <Pressable
                    style={[s.chip, selectedCategory === "ALL" && s.chipActive]}
                    onPress={() => setSelectedCategory("ALL")}
                  >
                    <Text style={[s.chipText, selectedCategory === "ALL" && s.chipTextActive]}>
                      All
                    </Text>
                  </Pressable>
                  {categories.map((cat) => (
                    <Pressable
                      key={cat}
                      style={[s.chip, selectedCategory === cat && s.chipActive]}
                      onPress={() => setSelectedCategory(cat)}
                    >
                      <Text style={[s.chipText, selectedCategory === cat && s.chipTextActive]}>
                        {cat}
                      </Text>
                    </Pressable>
                  ))}
                </ScrollView>
              )}
              {filteredMenu.length === 0 ? (
                <Text style={s.mutedText}>
                  {menu.length === 0
                    ? "No menu items published yet. Ask your manager to add dishes in Restaurant Manager → Menu."
                    : "No matching menu items found."}
                </Text>
              ) : (
                <View style={s.menuList}>
                  {filteredMenu.map((x) => {
                    const qty = lines.find((l) => l.variantId === x.variantId)?.quantity ?? 0;
                    return (
                      <View key={x.variantId} style={[s.menuRow, qty > 0 && s.menuRowActive]}>
                        <View style={{ flex: 1 }}>
                          <Text style={s.menuName}>{x.name}</Text>
                          <Text style={s.menuMeta}>
                            {formatMoney(x.pricePesewas)} · {x.category ?? "Menu"}
                          </Text>
                        </View>
                        <View style={s.stepper}>
                          <Pressable
                            accessibilityRole="button"
                            accessibilityLabel={`Remove ${x.name}`}
                            disabled={busy || !!pending || qty === 0}
                            onPress={() => change(x.variantId, -1)}
                            style={[s.stepBtn, (busy || !!pending || qty === 0) && s.disabled]}
                          >
                            <Text style={s.stepBtnText}>−</Text>
                          </Pressable>
                          <Text style={s.stepQty}>{qty}</Text>
                          <Pressable
                            accessibilityRole="button"
                            accessibilityLabel={`Add ${x.name}`}
                            disabled={busy || !!pending}
                            onPress={() => change(x.variantId, 1)}
                            style={[s.stepBtn, (busy || !!pending) && s.disabled]}
                          >
                            <Text style={s.stepBtnText}>+</Text>
                          </Pressable>
                        </View>
                      </View>
                    );
                  })}
                </View>
              )}
            </View>

            <View style={s.sectionCard}>
              <View style={s.sectionHead}>
                <Text style={s.sectionTitle}>3. Review &amp; send</Text>
                <Text style={s.totalText}>
                  {itemCount} item{itemCount === 1 ? "" : "s"} · {formatMoney(total)}
                </Text>
              </View>
              {lines.length === 0 ? (
                <Text style={s.mutedText}>Tap + on dishes above to build the table order.</Text>
              ) : (
                lines.map((l) => (
                  <View key={l.variantId} style={s.reviewLine}>
                    <Text style={s.menuName}>
                      {menu.find((x) => x.variantId === l.variantId)?.name ?? l.variantId} × {l.quantity}
                    </Text>
                    <View style={s.courseRow}>
                      {WAITER_COURSES.map((c) => {
                        const active = l.course === c;
                        return (
                          <Pressable
                            key={c}
                            accessibilityRole="button"
                            accessibilityLabel={"Course " + c}
                            disabled={busy || !!pending}
                            onPress={() => setLineCourse(l.variantId, c)}
                            style={[
                              s.courseChip,
                              active && s.courseChipActive,
                              (busy || !!pending) && s.disabled,
                            ]}
                          >
                            <Text style={[s.courseChipText, active && s.courseChipTextActive]}>
                              {active ? "✓ " : ""}
                              {c}
                            </Text>
                          </Pressable>
                        );
                      })}
                    </View>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Item instructions"
                      placeholder="Item instructions (e.g. no pepper)"
                      placeholderTextColor={colors.subtle}
                      value={l.notes}
                      maxLength={200}
                      editable={!busy && !pending}
                      onChangeText={(v) =>
                        setLines((old) =>
                          old.map((x) => (x.variantId === l.variantId ? { ...x, notes: v } : x)),
                        )
                      }
                    />
                  </View>
                ))
              )}
              <TextInput
                style={s.input}
                accessibilityLabel="Order notes"
                placeholder="Order notes for the kitchen (optional)"
                placeholderTextColor={colors.subtle}
                maxLength={500}
                value={notes}
                editable={!busy && !pending}
                onChangeText={setNotes}
              />
              <ActionButton
                label={
                  pending
                    ? "Retry same submission"
                    : busy
                      ? "Sending…"
                      : activeAddOnOrderId
                        ? `Add to Table (${formatMoney(total)})`
                        : `Send to Kitchen (${formatMoney(total)})`
                }
                disabled={
                  !booted ||
                  storageBlocked ||
                  busy ||
                  (!pending && (!table || !lines.length || !selectedTable || !canSelectTable(selectedTable, orders)))
                }
                onPress={() => void submit()}
              />
              {(!!pending || storageBlocked) && (
                <ActionButton
                  label={pending ? "Discard pending order" : "Clear blocked draft"}
                  variant="danger"
                  disabled={busy}
                  onPress={() => void discardPending()}
                />
              )}
            </View>
          </>
        ) : (
          <>
            {guests.length > 0 && (
              <View style={s.sectionCard}>
                <View style={s.sectionHead}>
                  <Text style={s.sectionTitle}>Guest table requests</Text>
                  <StatusBadge label={`${guests.length} new`} tone="info" />
                </View>
                {guests.map((g) => (
                  <View key={g.id} style={s.orderCard}>
                    <View style={s.sectionHead}>
                      <Text style={s.orderTitle}>Table {g.tableNumber}</Text>
                      <Text style={s.totalText}>{formatMoney(g.totalPesewas)}</Text>
                    </View>
                    {g.items.map((i) => (
                      <Text key={i.variantId} style={s.menuMeta}>
                        {i.quantity} × {i.name}
                        {i.notes ? " (" + i.notes + ")" : ""}
                      </Text>
                    ))}
                    <View style={s.btnRow}>
                      <View style={{ flex: 1 }}>
                        <ActionButton
                          label="Accept & Send"
                          compact
                          disabled={busy}
                          onPress={() => void answerGuest(g, "accept")}
                        />
                      </View>
                      <View style={{ flex: 1 }}>
                        <ActionButton
                          label="Decline"
                          variant="danger"
                          compact
                          disabled={busy}
                          onPress={() => void answerGuest(g, "decline")}
                        />
                      </View>
                    </View>
                  </View>
                ))}
              </View>
            )}

            <View style={s.sectionCard}>
              <Text style={s.sectionTitle}>My active tables</Text>
              {!orders.length ? (
                <Text style={s.mutedText}>No active orders right now. Start a table order from New Order.</Text>
              ) : (
                orders.map((o) => (
                  <View key={o.orderId} style={s.orderCard}>
                    <View style={s.sectionHead}>
                      <Text style={s.orderTitle}>Table {o.tableNumber}</Text>
                      <StatusBadge label={o.kitchenStatus} tone={kitchenTone(o.kitchenStatus)} />
                    </View>
                    <Text style={s.menuMeta}>
                      {o.orderNumber} · {formatMoney(o.totalPesewas)} · {o.orderStatus}
                    </Text>
                    <View style={s.btnRow}>
                      {isOrderModifiableStatus(o.orderStatus) && (
                        <ActionButton
                          label="Add items"
                          variant="secondary"
                          compact
                          disabled={busy || !!pending || !tables.some((t) => t.currentOrderId === o.orderId)}
                          onPress={() => startAddItems(o)}
                        />
                      )}
                      {o.kitchenStatus === "READY" && (
                        <ActionButton
                          label="Mark served"
                          compact
                          disabled={busy}
                          onPress={() => void action(o, "served")}
                        />
                      )}
                      {o.kitchenStatus === "SERVED" && o.orderStatus === "PAID" && (
                        <ActionButton
                          label="Close table"
                          compact
                          disabled={busy}
                          onPress={() => void action(o, "close-table")}
                        />
                      )}
                      <ActionButton
                        label={o.billRequested ? "Bill requested" : "Request bill"}
                        variant="secondary"
                        compact
                        disabled={busy || o.billRequested || o.orderStatus !== "PENDING"}
                        onPress={() => void action(o, "bill")}
                      />
                    </View>
                  </View>
                ))
              )}
            </View>

            {others.length > 0 && (
              <View style={s.sectionCard}>
                <Text style={s.sectionTitle}>Colleagues&apos; tables</Text>
                {others.map((o) => (
                  <View key={o.orderId} style={s.orderCard}>
                    <View style={s.sectionHead}>
                      <Text style={s.orderTitle}>Table {o.tableNumber}</Text>
                      <StatusBadge label={o.kitchenStatus} tone={kitchenTone(o.kitchenStatus)} />
                    </View>
                    <Text style={s.menuMeta}>
                      {o.takenBy ?? "Another waiter"} · {o.orderNumber} · {formatMoney(o.totalPesewas)}
                    </Text>
                    <ActionButton
                      label="Take over"
                      variant="secondary"
                      compact
                      disabled={busy || !!pending}
                      onPress={() => confirmTakeOver(o)}
                    />
                  </View>
                ))}
              </View>
            )}
          </>
        )}
      </ScrollView>

      <View style={s.tabBar}>
        <Pressable
          style={[s.tabItem, tab === "order" && s.tabItemActive]}
          onPress={() => setTab("order")}
        >
          <Text style={[s.tabLabel, tab === "order" && s.tabLabelActive]}>
            New Order{itemCount > 0 ? ` (${itemCount})` : ""}
          </Text>
        </Pressable>
        <Pressable
          style={[s.tabItem, tab === "track" && s.tabItemActive]}
          onPress={() => setTab("track")}
        >
          <Text style={[s.tabLabel, tab === "track" && s.tabLabelActive]}>
            My Tables{attentionCount > 0 ? ` (${attentionCount})` : ""}
          </Text>
        </Pressable>
      </View>
    </SafeAreaView>
  );
}

function Root() {
  const hasConfiguredApiUrl = !__DEV__ && Boolean(getMobileConfig().apiUrl);
  const [url, setUrl] = useState(() => defaultServerUrl(Platform.OS, __DEV__));
  const [showServerUrl, setShowServerUrl] = useState(!hasConfiguredApiUrl);
  const [authMode, setAuthMode] = useState<"login" | "token">("login");
  const [identifier, setIdentifier] = useState("");
  const [password, setPassword] = useState("");
  const [challengeId, setChallengeId] = useState<string | null>(null);
  const [maskedEmail, setMaskedEmail] = useState<string | null>(null);
  const [maskedPhone, setMaskedPhone] = useState<string | null>(null);
  const [emailCode, setEmailCode] = useState("");
  const [smsCode, setSmsCode] = useState("");
  const [codeProgress, setCodeProgress] = useState(unverifiedCodes);
  const [token, setToken] = useState("");
  const [session, setSession] = useState<{ url: string; token: string } | null>(null);
  const [merchant, setMerchant] = useState<MerchantView | null>(null);
  const [merchants, setMerchants] = useState<MerchantView[]>([]);
  const [merchantRetry, setMerchantRetry] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");

  const client = useMemo(
    () => (session ? new ElepayClient(session.url, session.token) : null),
    [session],
  );

  useEffect(() => {
    let active = true;
    SecureStore.getItemAsync(SESSION)
      .then((raw) => {
        if (!active || !raw) return;
        const parsed = JSON.parse(raw) as { url?: unknown; token?: unknown };
        if (typeof parsed.url !== "string" || typeof parsed.token !== "string" || serverUrlProblem(parsed.url, __DEV__) !== null) {
          void SecureStore.deleteItemAsync(SESSION).catch(() => {});
          return;
        }
        setSession({ url: normalizeBaseUrl(parsed.url), token: parsed.token });
      })
      .catch((e) => {
        if (active) setError(message(e));
      });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    if (!client) return;
    let active = true;
    setError("");
    client
      .call<MerchantView[]>("/v1/merchants")
      .then((rows) => {
        if (!active) return;
        const allowed = rows.filter((x) => isWaiterRole(x.role));
        setMerchants(allowed);
        setMerchant(allowed.length === 1 ? allowed[0] : null);
        if (!allowed.length) {
          setError(
            "No waiter membership found. Ask your manager to invite this email or phone as a Waiter and assign your branch in Restaurant Manager → Team.",
          );
        }
      })
      .catch((e) => {
        if (active) setError(message(e));
      });
    return () => {
      active = false;
    };
  }, [client, merchantRetry]);

  async function completeSession(endpoint: string, accessToken: string) {
    const next = { url: endpoint, token: accessToken };
    const c = new ElepayClient(next.url, next.token);
    const memberships = await c.call<MerchantView[]>("/v1/merchants");
    if (!memberships.some((m) => isWaiterRole(m.role))) {
      throw new Error(
        "No waiter membership found. Ask your manager to invite this email or phone as a Waiter in Restaurant Manager → Team.",
      );
    }
    await SecureStore.setItemAsync(SESSION, JSON.stringify(next));
    setSession(next);
    setToken("");
    setPassword("");
    setChallengeId(null);
    setCodeProgress(unverifiedCodes);
    setEmailCode("");
    setSmsCode("");
    setNotice("");
  }

  async function login() {
    if (busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const endpoint = normalizeBaseUrl(url);
      const urlProblem = serverUrlProblem(endpoint, __DEV__);
      if (urlProblem) throw new Error(urlProblem);
      const c = new ElepayClient(endpoint);
      if (challengeId) {
        const codes = pendingSignInCodes(emailCode, smsCode, codeProgress);
        const res = await c.verifyEmailAndSms(challengeId, codes.email, codes.sms);
        if (!res.verified || !res.accessToken) {
          setCodeProgress({ emailVerified: res.emailVerified, smsVerified: res.smsVerified });
          if (res.emailVerified) setEmailCode("");
          if (res.smsVerified) setSmsCode("");
          setNotice(pendingSignInNotice(res));
          return;
        }
        await completeSession(endpoint, res.accessToken);
      } else if (authMode === "login") {
        if (!identifier.trim() || !password) {
          throw new Error("Enter your email or phone number and password.");
        }
        const ch = await c.loginWithPassword(identifier.trim(), password);
        setChallengeId(ch.challengeId);
        setCodeProgress({ emailVerified: ch.emailVerified, smsVerified: ch.smsVerified });
        setMaskedEmail(ch.maskedEmail);
        setMaskedPhone(ch.maskedPhone);
        setEmailCode("");
        setSmsCode("");
        setNotice("Verification codes sent to your email and SMS.");
      } else {
        if (!token.trim()) throw new Error("Enter a valid staff access token.");
        await completeSession(endpoint, token.trim());
      }
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  }

  async function resend() {
    if (!challengeId || busy) return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const c = new ElepayClient(normalizeBaseUrl(url));
      const ch = await c.resendVerificationCodes(challengeId);
      setChallengeId(ch.challengeId);
      setCodeProgress({ emailVerified: ch.emailVerified, smsVerified: ch.smsVerified });
      setMaskedEmail(ch.maskedEmail);
      setMaskedPhone(ch.maskedPhone);
      setEmailCode("");
      setSmsCode("");
      setNotice("Fresh Email & SMS codes sent.");
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  }

  async function logout() {
    try {
      if (client) {
        await client.call("/v1/auth/logout", { method: "POST" }).catch(() => {});
      }
      await SecureStore.deleteItemAsync(PENDING).catch(() => {});
      await SecureStore.deleteItemAsync(SESSION);
      setSession(null);
      setMerchant(null);
      setMerchants([]);
      setPassword("");
      setToken("");
      setChallengeId(null);
      setCodeProgress(unverifiedCodes);
      setError("");
      setNotice("");
    } catch (e) {
      Alert.alert("Sign-out failed", message(e));
    }
  }

  if (client && merchant) {
    return <Waiter key={merchant.id} client={client} merchant={merchant} logout={() => void logout()} />;
  }

  return (
    <SafeAreaView style={s.rootDark}>
      <StatusBar style="light" />
      <KeyboardAvoidingView
        style={{ flex: 1 }}
        behavior={Platform.OS === "ios" ? "padding" : undefined}
      >
        <ScrollView contentContainerStyle={s.authScroll} keyboardShouldPersistTaps="handled">
          <View style={s.brandBadge}>
            <Text style={s.brandMark}>E</Text>
          </View>
          <Text style={s.authTitle}>ELEPAY Waiter</Text>
          <Text style={s.authSubtitle}>
            Take table orders, track kitchen status, and request bills. Waiter access is granted by your restaurant manager.
          </Text>

          <View style={s.authCard}>
            {!!notice && (
              <View style={s.noticeBox}>
                <Text style={s.noticeText}>{notice}</Text>
              </View>
            )}
            {!!error && (
              <View style={s.errorBox}>
                <Text style={s.errorText}>{error}</Text>
              </View>
            )}

            {client ? (
              <>
                <Text style={s.sectionTitle}>
                  {merchants.length > 0 ? "Choose your restaurant" : "Waiting for invite"}
                </Text>
                {merchants.map((m) => (
                  <ActionButton key={m.id} label={m.tradingName} onPress={() => setMerchant(m)} />
                ))}
                {merchants.length === 0 && (
                  <ActionButton label="Check again" onPress={() => setMerchantRetry((n) => n + 1)} />
                )}
                <ActionButton label="Sign out" variant="secondary" onPress={() => void logout()} />
              </>
            ) : (
              <>
                {showServerUrl ? (
                  <>
                    <Text style={s.label}>ELEPAY Server URL</Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Server URL"
                      autoCapitalize="none"
                      autoCorrect={false}
                      editable={!challengeId}
                      placeholder={getMobileConfig().apiUrl || "https://"}
                      placeholderTextColor={colors.subtle}
                      value={url}
                      onChangeText={setUrl}
                    />
                  </>
                ) : !challengeId ? (
                  <Pressable style={s.serverToggle} onPress={() => setShowServerUrl(true)}>
                    <Text style={s.serverToggleText}>Change server</Text>
                  </Pressable>
                ) : null}

                {!challengeId && isDevSignInEnabled(__DEV__) && (
                  <View style={s.segment}>
                    {(["login", "token"] as const).map((m) => (
                      <Pressable
                        key={m}
                        style={[s.segBtn, authMode === m && s.segBtnActive]}
                        onPress={() => {
                          setAuthMode(m);
                          setError("");
                        }}
                      >
                        <Text style={[s.segText, authMode === m && s.segTextActive]}>
                          {m === "login" ? "Email & SMS" : "Staff Token"}
                        </Text>
                      </Pressable>
                    ))}
                  </View>
                )}

                {challengeId ? (
                  <>
                    <Text style={s.mutedText}>
                      Both codes sent to {maskedEmail ?? "your email"} and {maskedPhone ?? "your phone"} are required. You can verify them one at a time.
                    </Text>
                    <Text style={s.label}>
                      {codeProgress.emailVerified ? "Email verified" : "Email Verification Code"}
                    </Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Email code"
                      keyboardType="number-pad"
                      maxLength={6}
                      editable={!busy && !codeProgress.emailVerified}
                      placeholder={codeProgress.emailVerified ? "Verified" : "6-digit email code"}
                      placeholderTextColor={colors.subtle}
                      value={emailCode}
                      onChangeText={(v) => setEmailCode(v.replace(/\D/g, "").slice(0, 6))}
                    />
                    <Text style={s.label}>
                      {codeProgress.smsVerified ? "SMS verified" : "SMS Verification Code"}
                    </Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="SMS code"
                      keyboardType="number-pad"
                      maxLength={6}
                      editable={!busy && !codeProgress.smsVerified}
                      placeholder={codeProgress.smsVerified ? "Verified" : "6-digit SMS code"}
                      placeholderTextColor={colors.subtle}
                      value={smsCode}
                      onChangeText={(v) => setSmsCode(v.replace(/\D/g, "").slice(0, 6))}
                    />
                    <Pressable style={s.primaryBtn} disabled={busy} onPress={() => void login()}>
                      {busy ? (
                        <ActivityIndicator color="#fff" />
                      ) : (
                        <Text style={s.primaryBtnText}>Verify codes</Text>
                      )}
                    </Pressable>
                    <View style={s.linkRow}>
                      <Pressable disabled={busy} onPress={() => void resend()}>
                        <Text style={s.linkText}>Resend codes</Text>
                      </Pressable>
                      <Pressable
                        disabled={busy}
                        onPress={() => {
                          setChallengeId(null);
                          setCodeProgress(unverifiedCodes);
                          setEmailCode("");
                          setSmsCode("");
                          setError("");
                          setNotice("");
                        }}
                      >
                        <Text style={s.linkText}>Back</Text>
                      </Pressable>
                    </View>
                  </>
                ) : authMode === "login" ? (
                  <>
                    <Text style={s.label}>Email or Phone Number</Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Email or phone"
                      autoCapitalize="none"
                      autoCorrect={false}
                      placeholder="Email or mobile number"
                      placeholderTextColor={colors.subtle}
                      value={identifier}
                      onChangeText={setIdentifier}
                    />
                    <Text style={s.label}>Password</Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Password"
                      secureTextEntry
                      placeholder="Enter your password"
                      placeholderTextColor={colors.subtle}
                      value={password}
                      onChangeText={setPassword}
                    />
                    <Pressable
                      style={[s.primaryBtn, busy && s.disabled]}
                      disabled={busy}
                      onPress={() => void login()}
                    >
                      {busy ? (
                        <ActivityIndicator color="#fff" />
                      ) : (
                        <Text style={s.primaryBtnText}>Continue with Email &amp; SMS Code</Text>
                      )}
                    </Pressable>
                  </>
                ) : (
                  <>
                    <Text style={s.mutedText}>Sign in with a staff access token (dev only).</Text>
                    <TextInput
                      style={s.input}
                      accessibilityLabel="Staff token"
                      secureTextEntry
                      autoCapitalize="none"
                      autoCorrect={false}
                      placeholder="Access token"
                      placeholderTextColor={colors.subtle}
                      value={token}
                      onChangeText={setToken}
                    />
                    <Pressable
                      style={[s.primaryBtn, busy && s.disabled]}
                      disabled={busy}
                      onPress={() => void login()}
                    >
                      {busy ? (
                        <ActivityIndicator color="#fff" />
                      ) : (
                        <Text style={s.primaryBtnText}>Sign in</Text>
                      )}
                    </Pressable>
                  </>
                )}
              </>
            )}
          </View>
        </ScrollView>
      </KeyboardAvoidingView>
    </SafeAreaView>
  );
}

export default function App() {
  return (
    <SafeAreaProvider>
      <Root />
    </SafeAreaProvider>
  );
}

const s = StyleSheet.create({
  rootDark: { flex: 1, backgroundColor: colors.greenDeep },
  body: { flex: 1, backgroundColor: colors.bg },
  header: {
    flexDirection: "row",
    alignItems: "center",
    backgroundColor: colors.greenDeep,
    paddingHorizontal: spacing.md,
    paddingVertical: 12,
    gap: 8,
  },
  brandLine: { flexDirection: "row", alignItems: "center", gap: 6 },
  headerBrand: { color: colors.gold, fontSize: 10, fontWeight: "800", letterSpacing: 1 },
  rolePill: {
    backgroundColor: "rgba(56,189,248,0.2)",
    paddingHorizontal: 6,
    paddingVertical: 1,
    borderRadius: radius.pill,
  },
  rolePillText: { color: "#BAE6FD", fontSize: 9, fontWeight: "800", letterSpacing: 0.6 },
  headerName: { color: "#fff", fontSize: 17, fontWeight: "800", marginTop: 1 },
  signOutBtn: {
    paddingHorizontal: 10,
    paddingVertical: 6,
    borderRadius: radius.xs,
    borderWidth: 1,
    borderColor: "rgba(255,255,255,0.22)",
  },
  signOutText: { color: "rgba(255,255,255,0.85)", fontSize: 12, fontWeight: "600" },
  content: { padding: spacing.md, gap: spacing.md, paddingBottom: 32 },
  sectionCard: {
    backgroundColor: colors.surface,
    borderRadius: radius.md,
    borderWidth: 1,
    borderColor: colors.line,
    padding: spacing.md,
    gap: 10,
  },
  sectionHead: { flexDirection: "row", justifyContent: "space-between", alignItems: "center", gap: 8 },
  sectionTitle: { fontWeight: "800", fontSize: 16, color: colors.ink },
  mutedText: { fontSize: 13, color: colors.muted, lineHeight: 19 },
  totalText: { fontSize: 14, fontWeight: "800", color: colors.greenDeep },
  tableGrid: { flexDirection: "row", flexWrap: "wrap", gap: 8 },
  tableTile: {
    minWidth: "46%",
    flexGrow: 1,
    padding: 12,
    borderRadius: radius.sm,
    borderWidth: 1.5,
    borderColor: colors.lineStrong,
    backgroundColor: colors.surfaceAlt,
  },
  tableTileActive: { borderColor: colors.green, backgroundColor: colors.greenSoft },
  tableTileDisabled: { opacity: 0.45 },
  tableNum: { fontSize: 15, fontWeight: "800", color: colors.ink },
  tableNumActive: { color: colors.greenDeep },
  tableMeta: { fontSize: 12, color: colors.muted, marginTop: 2 },
  tableMetaActive: { color: colors.greenDeep },
  infoStrip: {
    backgroundColor: colors.infoBg,
    borderWidth: 1,
    borderColor: colors.infoBorder,
    borderRadius: radius.xs,
    padding: 8,
  },
  infoStripText: { color: colors.info, fontSize: 12, fontWeight: "700" },
  chipRow: { flexDirection: "row", gap: 6, paddingVertical: 2 },
  chip: {
    paddingHorizontal: 12,
    paddingVertical: 6,
    borderRadius: radius.pill,
    backgroundColor: colors.surfaceAlt,
    borderWidth: 1,
    borderColor: colors.line,
  },
  chipActive: { backgroundColor: colors.greenDeep, borderColor: colors.greenDeep },
  chipText: { fontSize: 12, fontWeight: "700", color: colors.inkSecondary },
  chipTextActive: { color: "#fff" },
  menuList: { gap: 8 },
  menuRow: {
    flexDirection: "row",
    alignItems: "center",
    gap: 10,
    padding: 10,
    borderRadius: radius.sm,
    borderWidth: 1,
    borderColor: colors.line,
    backgroundColor: colors.surfaceAlt,
  },
  menuRowActive: { borderColor: colors.green, backgroundColor: colors.greenSubtle },
  menuName: { fontSize: 14, fontWeight: "700", color: colors.ink },
  menuMeta: { fontSize: 12, color: colors.muted, marginTop: 2 },
  stepper: {
    flexDirection: "row",
    alignItems: "center",
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderColor: colors.lineStrong,
    borderRadius: radius.xs,
  },
  stepBtn: { width: 34, height: 34, alignItems: "center", justifyContent: "center" },
  stepBtnText: { fontSize: 18, fontWeight: "800", color: colors.greenDeep },
  stepQty: { minWidth: 24, textAlign: "center", fontSize: 14, fontWeight: "800", color: colors.ink },
  reviewLine: {
    gap: 8,
    paddingBottom: 10,
    borderBottomWidth: 1,
    borderBottomColor: colors.line,
  },
  orderCard: {
    borderWidth: 1,
    borderColor: colors.line,
    borderRadius: radius.sm,
    padding: 12,
    backgroundColor: colors.surfaceAlt,
    gap: 6,
  },
  orderTitle: { fontSize: 15, fontWeight: "800", color: colors.ink },
  btnRow: { flexDirection: "row", flexWrap: "wrap", gap: 8, marginTop: 4 },
  badge: {
    paddingHorizontal: 8,
    paddingVertical: 3,
    borderRadius: radius.pill,
    borderWidth: 1,
  },
  badgeText: { fontSize: 11, fontWeight: "800" },
  button: {
    backgroundColor: colors.green,
    paddingHorizontal: 14,
    paddingVertical: 12,
    borderRadius: radius.sm,
    minHeight: 44,
    justifyContent: "center",
    alignItems: "center",
  },
  buttonSecondary: {
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderColor: colors.lineStrong,
  },
  buttonDanger: {
    backgroundColor: colors.dangerBg,
    borderWidth: 1,
    borderColor: colors.dangerBorder,
  },
  buttonCompact: { paddingVertical: 8, minHeight: 36 },
  buttonText: { color: "#fff", fontWeight: "700", fontSize: 14, textAlign: "center" },
  buttonTextSecondary: { color: colors.ink },
  buttonTextDanger: { color: colors.danger },
  buttonTextCompact: { fontSize: 12 },
  disabled: { opacity: 0.45 },
  input: {
    borderWidth: 1,
    borderColor: colors.lineStrong,
    borderRadius: radius.sm,
    paddingHorizontal: 12,
    paddingVertical: 10,
    backgroundColor: "#fff",
    color: colors.ink,
    fontSize: 14,
  },
  errorBanner: { backgroundColor: colors.dangerBg, paddingHorizontal: spacing.md, paddingVertical: 10 },
  errorBannerText: { color: colors.danger, fontSize: 13, fontWeight: "600" },
  noticeBanner: { backgroundColor: colors.okBg, paddingHorizontal: spacing.md, paddingVertical: 10 },
  noticeBannerText: { color: colors.ok, fontSize: 13, fontWeight: "700" },
  courseRow: { flexDirection: "row", flexWrap: "wrap", gap: 6 },
  courseChip: {
    paddingHorizontal: 10,
    paddingVertical: 5,
    borderRadius: radius.pill,
    borderWidth: 1,
    borderColor: colors.lineStrong,
    backgroundColor: colors.surface,
  },
  courseChipActive: { backgroundColor: colors.green, borderColor: colors.green },
  courseChipText: { fontSize: 11, fontWeight: "700", color: colors.inkSecondary },
  courseChipTextActive: { color: "#fff" },
  tabBar: {
    flexDirection: "row",
    backgroundColor: colors.surface,
    borderTopWidth: 1,
    borderTopColor: colors.line,
    paddingHorizontal: 8,
    paddingVertical: 6,
    gap: 6,
  },
  tabItem: { flex: 1, alignItems: "center", paddingVertical: 10, borderRadius: radius.sm },
  tabItemActive: { backgroundColor: colors.greenSoft },
  tabLabel: { fontSize: 14, fontWeight: "600", color: colors.muted },
  tabLabelActive: { color: colors.greenDeep, fontWeight: "800" },
  authScroll: { flexGrow: 1, justifyContent: "center", padding: spacing.lg },
  brandBadge: {
    width: 52,
    height: 52,
    borderRadius: 15,
    backgroundColor: colors.gold,
    alignItems: "center",
    justifyContent: "center",
    marginBottom: spacing.sm,
  },
  brandMark: { fontSize: 26, fontWeight: "800", color: colors.greenDeep },
  authTitle: { fontSize: 26, fontWeight: "800", color: "#fff" },
  authSubtitle: { fontSize: 14, color: "#CFE4DA", marginTop: 4, marginBottom: spacing.lg },
  authCard: {
    backgroundColor: colors.surface,
    borderRadius: radius.lg,
    padding: spacing.lg,
    gap: spacing.sm,
  },
  label: { fontSize: 13, fontWeight: "600", color: colors.inkSecondary, marginTop: spacing.xs },
  segment: {
    flexDirection: "row",
    backgroundColor: colors.surfaceAlt,
    borderRadius: radius.sm,
    padding: 4,
    gap: 4,
  },
  segBtn: { flex: 1, paddingVertical: 8, alignItems: "center", borderRadius: 6 },
  segBtnActive: { backgroundColor: colors.surface, elevation: 1 },
  segText: { fontSize: 12, fontWeight: "600", color: colors.muted },
  segTextActive: { color: colors.green },
  linkRow: { flexDirection: "row", justifyContent: "space-between", marginTop: 4 },
  linkText: { fontSize: 13, fontWeight: "600", color: colors.green },
  noticeBox: { backgroundColor: colors.greenSoft, borderRadius: radius.sm, padding: spacing.sm },
  noticeText: { color: colors.greenDeep, fontSize: 13, fontWeight: "600" },
  errorBox: { backgroundColor: colors.dangerBg, borderRadius: radius.sm, padding: spacing.sm },
  errorText: { color: colors.danger, fontSize: 13, fontWeight: "500" },
  primaryBtn: {
    backgroundColor: colors.green,
    borderRadius: radius.sm,
    paddingVertical: 14,
    alignItems: "center",
    marginTop: spacing.sm,
  },
  primaryBtnText: { color: "#fff", fontSize: 15, fontWeight: "700" },
  serverToggle: { alignSelf: "flex-end", paddingVertical: 2 },
  serverToggleText: { color: colors.green, fontSize: 12, fontWeight: "700" },
});
