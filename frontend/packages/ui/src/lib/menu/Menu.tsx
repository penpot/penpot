import {
  Header,
  Menu as RACMenu,
  MenuItem as RACMenuItem,
  MenuSection as RACMenuSection,
  Popover,
  Separator,
  SubmenuTrigger,
} from "react-aria-components";
import type { Key, Selection } from "@react-types/shared";
import {
  createContext,
  Fragment,
  useCallback,
  useContext,
  useEffect,
  useId,
  useRef,
  useState,
  type MouseEvent as ReactMouseEvent,
  type ReactNode,
  type RefObject,
} from "react";
import { createPortal } from "react-dom";
import styles from "./Menu.module.scss";

// A number is treated as a pixel count, so callers can pass either a plain
// number (320) or any other valid CSS length ("20rem").
type CssLength = number | string;

function cssLength(value: CssLength | undefined): string | undefined {
  if (value == null) return undefined;
  return typeof value === "number" ? `${value}px` : value;
}

// SubMenu's own nested flyout popover renders an independent RACMenu (see
// below), so a density set on the root Menu/ContextMenu wouldn't otherwise
// reach it — this carries it down so every level of a menu, flyouts
// included, stays visually consistent without repeating the prop on each
// SubMenu.
const MenuDensityContext = createContext(false);

type Placement =
  | "top"
  | "top start"
  | "top end"
  | "bottom"
  | "bottom start"
  | "bottom end"
  | "left"
  | "left top"
  | "left bottom"
  | "right"
  | "right top"
  | "right bottom";

// SubMenu needs a way to close the whole tree (not just its own level) when
// one of its items is selected. MenuTrigger normally provides this via a
// shared RootMenuTriggerStateContext, but Menu/ContextMenu don't use
// MenuTrigger (see below), so that context is never established — this
// fills the same role explicitly.
//
// closing both the root and the submenu popovers at once (rather than just
// the submenu, which is the only thing react-aria itself does on select)
// has to skip their closing CSS animation: react-aria detects animation end
// via each popover's own `getAnimations()`, and closing both simultaneously
// leaves their animations permanently stuck at "running" — neither ever
// settles, so neither popover ever actually unmounts. shouldSkipAnimation
// sidesteps that by closing instantly instead, shared here so the root's
// own Popover and every nested SubMenu's Popover skip it together.
interface MenuCloseController {
  closeAll: () => void;
  shouldSkipAnimation: boolean;
}
const MenuCloseContext = createContext<MenuCloseController | null>(null);

// Lets a "drilldown" SubMenu (see below) replace the menu's own content with
// its items instead of opening a nested flyout popover, for trees too deep
// or too wide for a chain of flyouts (e.g. move-to-project, which nests
// team -> project). Menu/ContextMenu each own one navigation stack and
// provide this to their entire content tree, so a drilldown SubMenu nested
// inside another drilldown SubMenu still drills into the same stack.
interface MenuNavigationController {
  drillIn: (label: ReactNode, content: ReactNode) => void;
}
const MenuNavigationContext = createContext<MenuNavigationController | null>(
  null,
);

interface NavigationLevel {
  // Distinct per push, so switching levels always fully unmounts the
  // previous level's items and mounts the new ones, rather than updating
  // them in place — react-stately's Collection requires each item's id to
  // stay stable across an update, but the back item's label and every item
  // underneath it genuinely change identity between levels, so this forces
  // a remount instead (React.Fragment key) rather than an update.
  key: string;
  label: ReactNode;
  content: ReactNode;
}

// Renders the back item + separator for whatever level of the navigation
// stack is current, and provides drillIn to the rest of `children`. Shared
// between Menu and ContextMenu, which each keep their own stack (a
// drilldown inside one popover has no bearing on the other).
//
// A drilled-in level replaces the root's content in the same popover, which
// otherwise lets react-aria re-run its own flip/collision positioning
// against the new (possibly shorter/narrower) content — jumping the popover
// to a different edge mid-navigation, even though it never moved from the
// caller's point of view. isDrilledIn lets the caller disable react-aria's
// live repositioning for as long as any level is drilled in, so the edge it
// already resolved for the root stays pinned and only the opposite edge
// grows or shrinks with each level's actual content.
function useMenuNavigation(children: ReactNode, isOpen: boolean | undefined) {
  const [stack, setStack] = useState<NavigationLevel[]>([]);
  const nextLevelKey = useRef(0);
  const menuRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!isOpen) setStack([]);
  }, [isOpen]);

  const drillIn = useCallback((label: ReactNode, content: ReactNode) => {
    nextLevelKey.current += 1;
    const key = `level-${nextLevelKey.current}`;
    setStack((prev) => [...prev, { key, label, content }]);
  }, []);

  const drillBack = useCallback(() => {
    setStack((prev) => prev.slice(0, -1));
  }, []);

  const current = stack[stack.length - 1];

  const content = (
    <MenuNavigationContext.Provider value={{ drillIn }}>
      <Fragment key={current ? current.key : "root"}>
        {current && (
          <>
            <MenuItem
              id="__menu-back"
              className={styles.backItem}
              textValue={
                typeof current.label === "string" ? current.label : undefined
              }
              shouldCloseOnSelect={false}
              onAction={drillBack}
            >
              <svg
                className={styles.subMenuChevron}
                viewBox="0 0 16 16"
                aria-hidden="true"
              >
                <path
                  d="M10 4l-4 4 4 4"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.5"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                />
              </svg>
              <span className={styles.menuItemLabel}>{current.label}</span>
            </MenuItem>
            <MenuSeparator />
          </>
        )}
        {current ? current.content : children}
      </Fragment>
    </MenuNavigationContext.Provider>
  );

  return { content, menuRef, isDrilledIn: !!current };
}

// Menu/ContextMenu deliberately don't use react-aria-components' own
// MenuTrigger (see the comments on each below), so they also don't get its
// built-in RootMenuTriggerStateContext coordination that would otherwise
// close one open instance when another opens elsewhere — e.g. right-clicking
// file B while file A's context menu is still open should close A's, the
// way a native OS context menu would, but each Menu/ContextMenu here is an
// independent instance (one per row) with no shared ancestor to hold that
// state. A window-level broadcast fills the same role without requiring
// one: opening announces this instance's id, and every other mounted
// instance closes itself on hearing an id that isn't its own.
const GLOBAL_OPEN_EVENT = "penpot-ds-menu-open";

function useSoloOpen(isOpen: boolean | undefined, close: () => void) {
  const id = useId();

  useEffect(() => {
    if (!isOpen) return;
    window.dispatchEvent(new CustomEvent(GLOBAL_OPEN_EVENT, { detail: id }));
  }, [isOpen, id]);

  useEffect(() => {
    const onOtherOpen = (e: Event) => {
      if ((e as CustomEvent).detail !== id) close();
    };
    window.addEventListener(GLOBAL_OPEN_EVENT, onOtherOpen);
    return () => window.removeEventListener(GLOBAL_OPEN_EVENT, onOtherOpen);
  }, [id, close]);
}

// isNonModal (see the comment on Menu's own Popover below) has a side
// effect beyond the inert-marking it's there to avoid: react-aria's
// Popover only wires up its own click-outside-closes behavior when it
// considers itself dismissable, which — for a plain Menu/ContextMenu (not
// a SubmenuTrigger's nested flyout) — isNonModal forces off entirely, and
// that isn't something a prop can turn back on independently. This
// restores it directly: any pointerdown that lands outside the popover's
// own content closes it, exactly like a normal dismissable popover would.
function useCloseOnOutsideClick(
  isOpen: boolean | undefined,
  popoverRef: RefObject<HTMLElement | null>,
  close: () => void,
  ignoreRef?: RefObject<HTMLElement | null>,
) {
  useEffect(() => {
    if (!isOpen) return;
    const onPointerDown = (e: PointerEvent) => {
      const target = e.target as Node;
      // A root Popover wraps its own content in a display:contents div and
      // portals every SubmenuTrigger's nested popover into that same div, so
      // a flyout submenu is a *sibling* of this popover, not a descendant.
      // Testing the parent instead treats the whole popover group as inside.
      const group = popoverRef.current?.parentElement ?? popoverRef.current;
      if (group?.contains(target)) return;
      if (ignoreRef?.current?.contains(target)) return;
      close();
    };
    document.addEventListener("pointerdown", onPointerDown);
    return () => document.removeEventListener("pointerdown", onPointerDown);
  }, [isOpen, popoverRef, close, ignoreRef]);
}

// Lets a menu (or one MenuSection of it) show which items are chosen: a
// selected item gets aria-checked and the DS tick at the end of its row.
// react-aria keeps a "single" menu closing on pick and a "multiple" one
// open; an item's shouldCloseOnSelect overrides that either way.
interface SelectionProps {
  selectionMode?: "single" | "multiple";
  selectedKeys?: Iterable<Key>;
  onSelectionChange?: (keys: Selection) => void;
}

interface MenuProps extends SelectionProps {
  isOpen?: boolean;
  onOpenChange?: (isOpen: boolean) => void;
  trigger?: ReactNode;
  children: ReactNode;
  placement?: Placement;
  className?: string;
  triggerClassName?: string;
  onAction?: (key: Key) => void;
  // Caps how wide the popover (and every flyout SubMenu nested in it) can
  // grow. A number is a pixel count; the existing min-inline-size still
  // wins if it's larger than this.
  // @default 250
  maxWidth?: CssLength;
  // Shrinks every item (this menu's own and every nested flyout SubMenu's)
  // to a 28px row, for lists dense enough that the default 32px adds up.
  isDense?: boolean;
}

// MenuTrigger normally locates the trigger's DOM node by requiring its
// child to be "pressable" (call usePress() itself, as react-aria-components'
// own Button does). Penpot's DS buttons are plain rumext components that
// don't do that, so MenuTrigger silently gets a null triggerRef and the
// Popover falls back to positioning at (0, 0). As with ContextMenu below,
// this drives the trigger ref explicitly instead of relying on that
// detection.
export function Menu({
  isOpen,
  onOpenChange,
  trigger,
  children,
  placement = "bottom start",
  className,
  triggerClassName,
  onAction,
  maxWidth = 250,
  isDense = false,
  selectionMode,
  selectedKeys,
  onSelectionChange,
}: MenuProps) {
  const triggerRef = useRef<HTMLDivElement>(null);
  const popoverRef = useRef<HTMLDivElement>(null);
  const triggerId = useId();
  const [shouldSkipAnimation, setShouldSkipAnimation] = useState(false);
  const {
    content: navigationContent,
    menuRef,
    isDrilledIn,
  } = useMenuNavigation(children, isOpen);

  useEffect(() => {
    if (isOpen) setShouldSkipAnimation(false);
  }, [isOpen]);

  const closeController: MenuCloseController = {
    closeAll: () => {
      setShouldSkipAnimation(true);
      onOpenChange?.(false);
    },
    shouldSkipAnimation,
  };

  // Closing (any reason: outside click, Escape, item select) skips the exit
  // animation — the trigger can be asked to reopen this same Popover at any
  // moment (another click on it), and if that lands while the previous
  // instance is still mid exit-fade, the Popover can fail to reopen or
  // briefly show both. Skipping the exit keeps the DOM state unambiguous by
  // the time any subsequent open request comes in.
  const handleOpenChange = useCallback(
    (open: boolean) => {
      if (!open) setShouldSkipAnimation(true);
      onOpenChange?.(open);
    },
    [onOpenChange],
  );

  const close = useCallback(() => handleOpenChange(false), [handleOpenChange]);
  useSoloOpen(isOpen, close);
  // The trigger is excluded: it owns the open state, so closing here on the
  // pointerdown of a click meant to toggle the menu shut would let that
  // click's own handler read the already-false state and reopen it.
  useCloseOnOutsideClick(isOpen, popoverRef, close, triggerRef);

  return (
    <MenuCloseContext.Provider value={closeController}>
      <div
        className={`${styles.menuTrigger} ${triggerClassName ?? ""}`}
        ref={triggerRef}
        id={triggerId}
      >
        {trigger}
      </div>
      <Popover
        ref={popoverRef}
        triggerRef={triggerRef}
        isOpen={isOpen}
        onOpenChange={handleOpenChange}
        placement={placement}
        offset={4}
        className={styles.popover}
        shouldSkipAnimation={shouldSkipAnimation}
        // Once a drilldown level is showing, freeze the popover's resolved
        // edge instead of letting react-aria re-run its flip/collision
        // logic against that level's own (possibly shorter/narrower)
        // content — see the comment on useMenuNavigation above.
        shouldUpdatePosition={!isDrilledIn}
        // A menu is a lightweight, dismissable overlay, not a true modal —
        // Popover treats itself as modal by default, which marks the rest
        // of the app inert (unfocusable and unclickable) while it's open.
        // That's correct for a real Dialog, but here it silently breaks any
        // interaction with the rest of the page (e.g. right-clicking a
        // different row to open its own context menu) until this one
        // closes.
        isNonModal
        // usePopover hardcodes shouldCloseOnBlur, and useOverlay honors it
        // regardless of isNonModal: focus leaving the popover closes it. The
        // trigger takes focus on its own pointerdown, so without this the
        // menu closes there and the click that follows — reading an open
        // state that is already false — reopens it, leaving a trigger wired
        // to a toggle unable to ever close it. This is the one exception
        // useOverlay consults before closing on blur.
        shouldCloseOnInteractOutside={(el) => !triggerRef.current?.contains(el)}
      >
        <RACMenu
          ref={menuRef}
          aria-labelledby={triggerId}
          className={`${styles.menu} ${isDense ? styles.menuDense : ""} ${className ?? ""}`}
          style={{ maxInlineSize: cssLength(maxWidth) }}
          onAction={onAction}
          selectionMode={selectionMode}
          selectedKeys={selectedKeys}
          onSelectionChange={onSelectionChange}
          onClose={() => handleOpenChange(false)}
          autoFocus="first"
        >
          <MenuDensityContext.Provider value={isDense}>
            {navigationContent}
          </MenuDensityContext.Provider>
        </RACMenu>
      </Popover>
    </MenuCloseContext.Provider>
  );
}

interface MenuItemProps {
  id?: Key;
  children: ReactNode;
  isDisabled?: boolean;
  onAction?: () => void;
  className?: string;
  textValue?: string;
  // False for an item that navigates (a drilldown SubMenu's own trigger row,
  // the back item) instead of performing an action the menu should close
  // after. Defaults to true, react-aria-components' own default.
  shouldCloseOnSelect?: boolean;
}

export function MenuItem({
  id,
  children,
  isDisabled,
  onAction,
  className,
  textValue,
  shouldCloseOnSelect,
}: MenuItemProps) {
  return (
    <RACMenuItem
      id={id}
      isDisabled={isDisabled}
      onAction={onAction}
      textValue={textValue}
      shouldCloseOnSelect={shouldCloseOnSelect}
      className={`${styles.menuItem} ${className ?? ""}`}
      // id is already a unique identifier every caller provides for its own
      // sake (selection, on-action); reusing it here means every item is
      // reachable in a test by that same id, with no separate prop to
      // remember to pass. SubMenu's own trigger row is a MenuItem too (see
      // below), so this covers it for free.
      data-testid={id != null ? String(id) : undefined}
    >
      {({ isSelected }) => (
        <>
          {
            // Only a plain string is wrapped for truncation: a SubMenu trigger's
            // children (subMenuLabel + subMenuChevron, see SubMenuTriggerContent
            // below) already truncate on their own, and wrapping that Fragment
            // in a second nowrap/ellipsis box here would clip the chevron along
            // with the label instead of leaving it visible.
            typeof children === "string" ? (
              <span className={styles.menuItemLabel}>{children}</span>
            ) : (
              children
            )
          }
          {isSelected && <MenuItemCheck />}
        </>
      )}
    </RACMenuItem>
  );
}

function SubMenuTriggerContent({ trigger }: { trigger: ReactNode }) {
  return (
    <>
      <span className={styles.subMenuLabel}>{trigger}</span>
      <svg
        className={styles.subMenuChevron}
        viewBox="0 0 16 16"
        aria-hidden="true"
      >
        <path
          d="M6 4l4 4-4 4"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.5"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
    </>
  );
}

interface SubMenuProps {
  id?: Key;
  trigger: ReactNode;
  children: ReactNode;
  isDisabled?: boolean;
  textValue?: string;
  className?: string;
  onAction?: (key: Key) => void;
  // "flyout" (default) opens a nested popover next to this item, like a
  // desktop context menu. "drilldown" replaces the parent menu's own
  // content with this submenu's items and adds a back item, for trees too
  // deep/wide for a chain of flyouts (e.g. move-to-project's team ->
  // project nesting). onAction is ignored in drilldown mode: its items sit
  // in the same RACMenu as everything else, so the root Menu/ContextMenu's
  // own onAction already sees them selected.
  variant?: "flyout" | "drilldown";
  // Only meaningful for the "flyout" variant: its nested popover is its own
  // RACMenu (see below), independent of the root's. A "drilldown" submenu
  // has no popover of its own to size — it renders straight into the root's,
  // which is sized by the root Menu/ContextMenu's own maxWidth instead.
  // @default 250
  maxWidth?: CssLength;
}

// The submenu's own trigger is always a MenuItem, which — unlike the
// arbitrary trigger passed to Menu/ContextMenu above — is a real
// react-aria-components element that forwards its ref properly. So
// SubmenuTrigger's built-in ref/positioning detection (the thing that
// doesn't work for Penpot's own DS buttons) works fine here, and this can
// use the plain react-aria-components composition.
export function SubMenu({
  id,
  trigger,
  children,
  isDisabled,
  textValue,
  className,
  onAction,
  variant = "flyout",
  maxWidth = 250,
}: SubMenuProps) {
  const closeController = useContext(MenuCloseContext);
  const navigation = useContext(MenuNavigationContext);
  const isDense = useContext(MenuDensityContext);

  if (variant === "drilldown") {
    return (
      <MenuItem
        id={id}
        isDisabled={isDisabled}
        textValue={textValue}
        className={styles.subMenuItem}
        shouldCloseOnSelect={false}
        onAction={() => navigation?.drillIn(trigger, children)}
      >
        <SubMenuTriggerContent trigger={trigger} />
      </MenuItem>
    );
  }

  return (
    <SubmenuTrigger>
      <MenuItem
        id={id}
        isDisabled={isDisabled}
        textValue={textValue}
        className={styles.subMenuItem}
      >
        <SubMenuTriggerContent trigger={trigger} />
      </MenuItem>
      <Popover
        className={styles.popover}
        offset={4}
        crossOffset={-4}
        shouldSkipAnimation={closeController?.shouldSkipAnimation}
        // See the isNonModal comment on Menu's own Popover above.
        isNonModal
      >
        <RACMenu
          className={`${styles.menu} ${isDense ? styles.menuDense : ""} ${className ?? ""}`}
          style={{ maxInlineSize: cssLength(maxWidth) }}
          onAction={(key) => {
            onAction?.(key);
            closeController?.closeAll();
          }}
          autoFocus="first"
        >
          {children}
        </RACMenu>
      </Popover>
    </SubmenuTrigger>
  );
}

// The DS tick (resources/images/icons/tick.svg), drawn inline like the
// submenu chevrons: this package can't use the app's icon sprite.
function MenuItemCheck() {
  return (
    <svg
      className={styles.menuItemCheck}
      viewBox="0 0 16 16"
      aria-hidden="true"
    >
      <path
        d="m13.333 4-7.333 7.333-3.333-3.333"
        fill="none"
        stroke="currentColor"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

interface MenuSectionProps extends SelectionProps {
  // Optional heading shown above the section's items; it also labels the
  // group for screen readers.
  title?: ReactNode;
  children: ReactNode;
  className?: string;
}

// Groups items under an optional heading. Each section can have its own
// selection, so one menu can mix a single-choice group with on/off items.
export function MenuSection({
  title,
  children,
  className,
  selectionMode,
  selectedKeys,
  onSelectionChange,
}: MenuSectionProps) {
  return (
    <RACMenuSection
      className={`${styles.section} ${className ?? ""}`}
      selectionMode={selectionMode}
      selectedKeys={selectedKeys}
      onSelectionChange={onSelectionChange}
    >
      {title != null && (
        <Header className={styles.sectionHeader}>{title}</Header>
      )}
      {children}
    </RACMenuSection>
  );
}

interface MenuSeparatorProps {
  className?: string;
}

export function MenuSeparator({ className }: MenuSeparatorProps) {
  return <Separator className={`${styles.separator} ${className ?? ""}`} />;
}

interface ContextMenuProps extends SelectionProps {
  trigger: ReactNode;
  children: ReactNode;
  "aria-label": string;
  placement?: Placement;
  className?: string;
  isDisabled?: boolean;
  onAction?: (key: Key) => void;
  // See the same props on Menu above.
  maxWidth?: CssLength;
  isDense?: boolean;
  // ContextMenu owns its open state (see the comment below on why it isn't
  // controlled like Menu is) — this only notifies the caller when that state
  // changes, e.g. to keep a trigger's own hover-only affordances visible for
  // as long as this stays open.
  onOpenChange?: (isOpen: boolean) => void;
}

// MenuTrigger's built-in press/context-menu detection only works when its
// child calls usePress() itself (e.g. react-aria-components' own Button).
// Penpot's own DS buttons aren't react-aria components, so instead of
// relying on that, this drives everything explicitly: a plain onContextMenu
// handler opens a standalone Popover anchored to an invisible element moved
// to the click position.
export function ContextMenu({
  trigger,
  children,
  "aria-label": ariaLabel,
  placement = "bottom start",
  className,
  isDisabled,
  onAction,
  maxWidth = 250,
  isDense = false,
  onOpenChange,
  selectionMode,
  selectedKeys,
  onSelectionChange,
}: ContextMenuProps) {
  const anchorRef = useRef<HTMLDivElement>(null);
  const popoverRef = useRef<HTMLDivElement>(null);
  const [isOpen, setIsOpen] = useState(false);
  const [shouldSkipAnimation, setShouldSkipAnimation] = useState(false);
  const {
    content: navigationContent,
    menuRef,
    isDrilledIn,
  } = useMenuNavigation(children, isOpen);

  useEffect(() => {
    if (isOpen) setShouldSkipAnimation(false);
  }, [isOpen]);

  // See the same handleOpenChange in Menu above: closing always skips the
  // exit animation so a right-click landing while the previous instance is
  // still mid exit-fade can't race it into failing to reopen.
  const handleOpenChange = useCallback(
    (open: boolean) => {
      if (!open) setShouldSkipAnimation(true);
      setIsOpen(open);
      onOpenChange?.(open);
    },
    [onOpenChange],
  );

  const handleContextMenu = useCallback(
    (e: ReactMouseEvent<HTMLDivElement>) => {
      if (isDisabled) return;
      e.preventDefault();
      const anchor = anchorRef.current;
      if (anchor) {
        anchor.style.left = `${e.clientX}px`;
        anchor.style.top = `${e.clientY}px`;
      }
      handleOpenChange(true);
    },
    [isDisabled, handleOpenChange],
  );

  const closeController: MenuCloseController = {
    // handleOpenChange already sets shouldSkipAnimation on close.
    closeAll: () => handleOpenChange(false),
    shouldSkipAnimation,
  };

  const close = useCallback(() => handleOpenChange(false), [handleOpenChange]);
  useSoloOpen(isOpen, close);
  useCloseOnOutsideClick(isOpen, popoverRef, close);

  return (
    <MenuCloseContext.Provider value={closeController}>
      <div
        className={styles.contextMenuTrigger}
        onContextMenu={handleContextMenu}
      >
        {trigger}
      </div>
      {createPortal(
        // Popover itself portals to document.body, so its anchor must too —
        // otherwise an ancestor with a CSS transform (a Storybook decorator,
        // or any app-level one) can make position: fixed here resolve
        // against that ancestor instead of the real viewport, while
        // clientX/clientY (used to place it) always stay viewport-relative.
        <div ref={anchorRef} className={styles.contextMenuAnchor} />,
        document.body,
      )}
      <Popover
        ref={popoverRef}
        triggerRef={anchorRef}
        isOpen={isOpen}
        onOpenChange={handleOpenChange}
        placement={placement}
        offset={0}
        className={styles.popover}
        shouldSkipAnimation={shouldSkipAnimation}
        // See the comment on Menu's own Popover above.
        shouldUpdatePosition={!isDrilledIn}
        // See the isNonModal comment on Menu's own Popover.
        isNonModal
      >
        <RACMenu
          ref={menuRef}
          aria-label={ariaLabel}
          className={`${styles.menu} ${isDense ? styles.menuDense : ""} ${className ?? ""}`}
          style={{ maxInlineSize: cssLength(maxWidth) }}
          onAction={onAction}
          selectionMode={selectionMode}
          selectedKeys={selectedKeys}
          onSelectionChange={onSelectionChange}
          onClose={() => handleOpenChange(false)}
          autoFocus="first"
        >
          <MenuDensityContext.Provider value={isDense}>
            {navigationContent}
          </MenuDensityContext.Provider>
        </RACMenu>
      </Popover>
    </MenuCloseContext.Provider>
  );
}
