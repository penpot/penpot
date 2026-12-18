import * as React from "react";
import Components from "@target/components";
import { userEvent, within, expect, waitFor } from "storybook/test";

const { Avatar } = Components;

export default {
  title: "Product/Avatar",
  component: Avatar,
  argTypes: {
    name: {
      control: { type: "text" },
    },
    url: {
      control: { type: "text" },
    },
    variant: {
      options: ["S", "M", "L"],
      control: { type: "select" },
    },
    selected: {
      control: { type: "boolean" },
    },
  },
  args: {
    name: "Ada Lovelace",
    url: "/images/avatar-blue.jpg",
    variant: "S",
    selected: false,
  },
  render: ({ name, url, ...args }) => {
    const profile = {
      id: "00000000-0000-0000-0000-000000000000",
      fullname: name,
    };
    if (url) {
      profile.photoUrl = url;
    }

    return <Avatar profile={profile} {...args} />;
  },
};

export const Default = {};

export const NoURL = {
  args: {
    url: null,
  },
};

export const Small = {
  args: {
    variant: "S",
  },
};

export const Medium = {
  args: {
    variant: "M",
  },
};

export const Large = {
  args: {
    variant: "L",
  },
};

export const Selected = {
  args: {
    selected: true,
  },
};

// A tall photo: the tooltip trigger must keep the avatar box, not the
// image ratio.
const tallImage =
  "data:image/svg+xml," +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" width="512" height="1024"><rect width="512" height="1024" fill="steelblue"/></svg>',
  );

export const TestNameTooltip = {
  args: {
    url: tallImage,
  },
  play: async ({ canvasElement, step }) => {
    const canvas = within(canvasElement);
    const image = canvas.getByRole("img", { name: "Ada Lovelace" });
    await waitFor(() => expect(image.complete).toBe(true));

    await step("The avatar has no native title", async () => {
      expect(canvasElement.querySelector("[title]")).toBeNull();
    });

    await step("The tooltip trigger fills the avatar box", async () => {
      const trigger = image.parentElement.parentElement;
      const avatar = trigger.parentElement;
      expect(trigger.getBoundingClientRect().height).toBe(
        avatar.getBoundingClientRect().height,
      );
    });

    await step("Hovering the avatar shows the name in a tooltip", async () => {
      await userEvent.hover(image);
      const tooltip = await within(document.body).findByRole(
        "tooltip",
        {},
        { timeout: 2000 },
      );
      expect(tooltip).toHaveTextContent("Ada Lovelace");
    });
  },
};
