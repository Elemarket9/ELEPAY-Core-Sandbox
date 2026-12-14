import { useState } from "react";
import { sandboxPaths } from "./sandboxNavigation";
import {
  BrandMark, IconActivity, IconArrowLeftRight, IconCheckCircle, IconChefHat,
  IconCreditCard, IconKey, IconMonitor, IconReceipt, IconSend, IconSmartphone,
  IconUtensils, IconWallet,
} from "./ui/Icons";

export const sandboxShowcases = [
  { id: "payments", label: "Payments", icon: IconCreditCard, target: sandboxPaths.merchant[0][1], cta: "Test a payment" },
  { id: "restaurant", label: "Restaurant", icon: IconUtensils, target: sandboxPaths.restaurant[0][1], cta: "Test a restaurant order" },
  { id: "wallet", label: "Wallet", icon: IconWallet, target: sandboxPaths.customer[0][1], cta: "Test the wallet" },
  { id: "developer", label: "API", icon: IconKey, target: sandboxPaths.developer[0][1], cta: "Explore the API" },
] as const;

type ShowcaseId = (typeof sandboxShowcases)[number]["id"];

function CheckoutExample() {
  return <div className="sb-v-payment">
    <div className="sb-v-sheet">
      <div className="sb-v-sheet-top"><BrandMark size={19} /> <strong>Demo checkout</strong></div>
      <p className="sb-v-amount">GH₵120<span>.00</span></p>
      <div className="sb-v-methods"><span><IconSmartphone size={15} /> Mobile money</span><span><IconCreditCard size={15} /> Card</span></div>
      <p className="sb-v-result"><IconCheckCircle size={16} /> Test payment complete</p>
    </div>
    <div className="sb-v-split">
      <p><IconArrowLeftRight size={17} /> <strong>Example split</strong></p>
      <div className="sb-v-bars" aria-hidden="true"><span /><span /></div>
      <dl><div><dt>Seller</dt><dd>GH₵100</dd></div><div><dt>Delivery</dt><dd>GH₵20</dd></div></dl>
    </div>
  </div>;
}

function RestaurantExample() {
  return <div className="sb-v-restaurant">
    <div className="sb-v-ticket">
      <span><IconReceipt size={17} /> Table 04</span><strong>2× Jollof, 1× water</strong>
    </div>
    <ol className="sb-v-steps">
      <li><IconUtensils size={24} /><strong>Waiter</strong><span>Order sent</span></li>
      <li><IconChefHat size={24} /><strong>Kitchen</strong><span>Marked ready</span></li>
      <li><IconMonitor size={24} /><strong>Register</strong><span>Sale closed</span></li>
    </ol>
  </div>;
}

function WalletExample() {
  return <div className="sb-v-wallet">
    <div className="sb-v-balance"><span><IconWallet size={16} /> Example balance</span><strong>GH₵245.00</strong></div>
    <div className="sb-v-movement"><IconSend size={18} /><span><strong>Test transfer</strong><small>Sent from wallet</small></span><b>−GH₵25</b></div>
    <div className="sb-v-movement"><IconArrowLeftRight size={18} /><span><strong>Test refund</strong><small>Returned to wallet</small></span><b>+GH₵15</b></div>
  </div>;
}

function DeveloperExample() {
  return <div className="sb-v-developer">
    <div className="sb-v-code"><span><IconKey size={17} /> API reference</span><code><b>GET</b> /v3/api-docs</code></div>
    <div className="sb-v-event"><IconActivity size={22} /><span><strong>Example webhook delivery</strong><small>Payment event</small></span><b>200 OK</b></div>
  </div>;
}

export function SandboxShowcase({ onSelect }: { onSelect: (href: string) => void }) {
  const [current, setCurrent] = useState<ShowcaseId>("payments");
  const entry = sandboxShowcases.find(item => item.id === current) ?? sandboxShowcases[0];
  return <section className="sb-v-showcase" aria-label="Visual examples of ELEPAY Core">
    <div className="sb-v-top"><span className="sb-v-status">Demo preview</span><span>Illustrated examples · Test data</span></div>
    <div className="sb-v-options" role="group" aria-label="Choose a visual example">
      {sandboxShowcases.map(({ id, label, icon: Icon }) => <button key={id} type="button" aria-pressed={current === id}
        aria-controls="sb-visual-example" onClick={() => setCurrent(id)}><Icon size={16} /> {label}</button>)}
    </div>
    <div className="sb-v-example" id="sb-visual-example">
      {current === "payments" && <CheckoutExample />}
      {current === "restaurant" && <RestaurantExample />}
      {current === "wallet" && <WalletExample />}
      {current === "developer" && <DeveloperExample />}
    </div>
    <a href="#sandbox-testing" className="sb-v-jump" onClick={() => onSelect(entry.target)}>{entry.cta} <span aria-hidden="true">↗</span></a>
  </section>;
}
