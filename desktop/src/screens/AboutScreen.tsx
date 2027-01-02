import React, { useState } from "react";
import { EdgeLinkLogoMark } from "../components/Icons";

const DESKTOP_LICENSES_SUMMARY = [
  {
    name: "Google AI Edge Gallery (Upstream Base)",
    license: "Apache License 2.0",
    copyright: "Copyright 2025 Google LLC",
  },
  {
    name: "Nunito Font Family",
    license: "SIL Open Font License 1.1",
    copyright: "Copyright 2014 The Nunito Project Authors",
  },
  {
    name: "Tauri",
    license: "Apache-2.0 OR MIT",
    copyright: "Copyright The Tauri Programme within The Commons Conservancy",
  },
  {
    name: "React & React DOM",
    license: "MIT",
    copyright: "Copyright Meta Platforms, Inc. and affiliates",
  },
  {
    name: "Lucide Icons",
    license: "ISC",
    copyright: "Copyright Lucide Contributors",
  },
  {
    name: "markdown-it, highlight.js, KaTeX, DOMPurify",
    license: "MIT / BSD-3-Clause / Apache-2.0",
    copyright: "Copyright respective open-source authors",
  },
  {
    name: "Tokio, Reqwest, Serde, Serde JSON, Rand",
    license: "MIT OR Apache-2.0",
    copyright: "Copyright respective Rust crate authors",
  },
];

export const AboutScreen: React.FC = () => {
  const [showFullNotice, setShowFullNotice] = useState(false);

  return (
    <div className="centered-home" style={{ maxWidth: 760 }}>
      <section className="m3-card" style={{ padding: 28, display: "flex", flexDirection: "column", gap: 18 }}>
        <div style={{ display: "flex", alignItems: "center", gap: 16 }}>
          <EdgeLinkLogoMark size={52} />
          <div>
            <h1 className="page-title" style={{ margin: 0 }}>EdgeLink</h1>
            <p className="muted" style={{ margin: "2px 0 0" }}>
              Version 1.0.0 &bull; Run AI models on a spare phone, controlled from your laptop.
            </p>
          </div>
        </div>

        <div
          style={{
            padding: "14px 16px",
            borderRadius: 14,
            background: "var(--md-surface-container-low)",
            border: "1px solid var(--md-outline-variant)",
            fontSize: 13,
            lineHeight: 1.55,
            display: "flex",
            flexDirection: "column",
            gap: 8,
          }}
        >
          <div>
            Based on <strong>Google AI Edge Gallery</strong> (Apache License 2.0).{" "}
            <strong>EdgeLink</strong> is an independent project and is not affiliated with or
            endorsed by Google.
          </div>
          <div className="muted">
            Model files are licensed separately by their publishers (for example, Gemma models are
            subject to the Gemma Terms of Use).
          </div>
        </div>

        <div>
          <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", marginBottom: 10 }}>
            <h2 style={{ margin: 0, fontSize: 16, fontWeight: 600 }}>Open-Source Licenses</h2>
            <button
              type="button"
              className="m3-btn outlined sm"
              onClick={() => setShowFullNotice((v) => !v)}
            >
              {showFullNotice ? "Hide Apache 2.0 Text" : "View Apache 2.0 Text"}
            </button>
          </div>

          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            {DESKTOP_LICENSES_SUMMARY.map((item) => (
              <div
                key={item.name}
                style={{
                  padding: "10px 14px",
                  borderRadius: 12,
                  background: "var(--md-surface-container)",
                  display: "flex",
                  justifyContent: "space-between",
                  alignItems: "center",
                  gap: 12,
                  flexWrap: "wrap",
                }}
              >
                <div>
                  <div style={{ fontWeight: 600, fontSize: 13 }}>{item.name}</div>
                  <div className="muted" style={{ fontSize: 12 }}>{item.copyright}</div>
                </div>
                <span
                  style={{
                    fontSize: 12,
                    fontWeight: 600,
                    padding: "4px 10px",
                    borderRadius: 999,
                    background: "var(--md-primary-container)",
                    color: "var(--md-on-primary-container)",
                  }}
                >
                  {item.license}
                </span>
              </div>
            ))}
          </div>

          {showFullNotice && (
            <pre
              style={{
                marginTop: 12,
                padding: 14,
                borderRadius: 12,
                background: "var(--md-surface-container-lowest)",
                border: "1px solid var(--md-outline-variant)",
                fontSize: 11.5,
                lineHeight: 1.5,
                whiteSpace: "pre-wrap",
                maxHeight: 280,
                overflowY: "auto",
              }}
            >
              {`Apache License, Version 2.0

Licensed under the Apache License, Version 2.0 (the "License"); you may not use this software except in compliance with the License. You may obtain a copy of the License at:

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.`}
            </pre>
          )}
        </div>
      </section>
    </div>
  );
};
