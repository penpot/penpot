//! `#[overridable]`: the dispatch Kitchen weaves into a function or
//! method that experiments override. Core never uses it: the Kitchen
//! weaver adds it in the woven tree.
//!
//! ```ignore
//! #[macros::overridable(target = "render.rs::sort_z_index",
//!                       versions(0 => crate::exp::tilt::sort_z_index))]
//! fn sort_z_index(ids: Vec<Uuid>) -> Vec<Uuid> { .. }
//! ```
//!
//! becomes core's function renamed to `sort_z_index__core`, one step
//! per version, and a dispatcher under the original name:
//!
//! - With none of the versions' experiments active, the dispatcher
//!   calls core's function after one check.
//! - Otherwise each step calls its version when the version's
//!   experiment is active, or the next step. The last step is core's.
//! - A version gets the same arguments, then `next`, a function pointer
//!   to the following step, then the experiment's variant. A method's
//!   version gets the receiver first, as an ordinary argument. The macro
//!   sees only the function, so an associated function with no receiver
//!   (`fn new() -> Self`) comes marked `associated`, and its steps go
//!   through `Self::`. A version
//!   declares `next`'s type itself: for `fn f(&mut self, a: A) -> R` on
//!   `T`, `next: fn(&mut T, A) -> R`; when the result borrows from the
//!   receiver, `next: for<'a> fn(&'a T) -> &'a R`.

use proc_macro2::{Span, TokenStream};
use quote::{format_ident, quote, quote_spanned};
use syn::parse::{Parse, ParseStream};
use syn::punctuated::Punctuated;
use syn::spanned::Spanned;
use syn::visit_mut::VisitMut;
use syn::{
    Attribute, FnArg, GenericParam, Ident, ItemFn, Lifetime, LitInt, LitStr, Pat, PatIdent,
    PatType, Path, ReturnType, Token, Type,
};

pub struct Version {
    index: LitInt,
    path: Path,
}

impl Parse for Version {
    fn parse(input: ParseStream) -> syn::Result<Self> {
        let index = input.parse()?;
        input.parse::<Token![=>]>()?;
        let path = input.parse()?;
        Ok(Self { index, path })
    }
}

pub struct Args {
    versions: Vec<Version>,
    associated: bool,
}

impl Parse for Args {
    fn parse(input: ParseStream) -> syn::Result<Self> {
        let mut versions = None;
        let mut associated = false;
        while !input.is_empty() {
            let key: Ident = input.parse()?;
            if key == "associated" {
                associated = true;
            } else if key == "target" {
                input.parse::<Token![=]>()?;
                input.parse::<LitStr>()?;
            } else if key == "versions" {
                let content;
                syn::parenthesized!(content in input);
                let list = Punctuated::<Version, Token![,]>::parse_terminated(&content)?;
                versions = Some(list.into_iter().collect::<Vec<_>>());
            } else {
                return Err(syn::Error::new(
                    key.span(),
                    "expected `target`, `associated` or `versions`",
                ));
            }
            if !input.is_empty() {
                input.parse::<Token![,]>()?;
            }
        }
        match versions {
            Some(versions) if !versions.is_empty() => Ok(Self {
                versions,
                associated,
            }),
            _ => Err(input.error("`versions(..)` must list at least one version")),
        }
    }
}

/// The receiver of a method, as the type steps and versions take.
struct Receiver {
    ty: Type,
}

/// Names the lifetimes an elided output borrows from the receiver, so
/// function pointer types can say them.
struct NameElided<'a> {
    lifetime: &'a Lifetime,
}

impl VisitMut for NameElided<'_> {
    fn visit_type_reference_mut(&mut self, reference: &mut syn::TypeReference) {
        if reference.lifetime.is_none() {
            reference.lifetime = Some(self.lifetime.clone());
        }
        syn::visit_mut::visit_type_reference_mut(self, reference);
    }

    fn visit_lifetime_mut(&mut self, lifetime: &mut Lifetime) {
        if lifetime.ident == "_" {
            *lifetime = self.lifetime.clone();
        }
    }
}

fn is_kept_on_core(attr: &Attribute) -> bool {
    let path = attr.path();
    path.is_ident("cfg") || path.is_ident("cfg_attr") || path.is_ident("allow")
}

fn cfg_attrs(attrs: &[Attribute]) -> Vec<&Attribute> {
    attrs
        .iter()
        .filter(|attr| attr.path().is_ident("cfg") || attr.path().is_ident("cfg_attr"))
        .collect()
}

fn unsupported(span: Span, what: &str) -> TokenStream {
    let message = format!("Kitchen can't override {what}");
    quote_spanned!(span => compile_error!(#message);)
}

pub fn expand(args: Args, item: ItemFn) -> TokenStream {
    let sig = &item.sig;
    if let Some(token) = &sig.asyncness {
        return unsupported(token.span(), "an async function");
    }
    if let Some(token) = &sig.unsafety {
        return unsupported(token.span(), "an unsafe function");
    }
    if let Some(token) = &sig.constness {
        return unsupported(token.span(), "a const function");
    }
    if let Some(variadic) = &sig.variadic {
        return unsupported(variadic.span(), "a variadic function");
    }
    if let Some(clause) = &sig.generics.where_clause {
        return unsupported(clause.span(), "a function with a where clause");
    }
    if let Some(param) = sig
        .generics
        .params
        .iter()
        .find(|param| !matches!(param, GenericParam::Lifetime(_)))
    {
        return unsupported(param.span(), "a generic function");
    }
    if let ReturnType::Type(_, ty) = &sig.output {
        if matches!(**ty, Type::ImplTrait(_)) {
            return unsupported(ty.span(), "a function that returns `impl Trait`");
        }
    }

    let name = &sig.ident;
    let core_name = format_ident!("{}__core", name);
    let step_name = |k: usize| format_ident!("{}__kitchen_step_{}", name, k);
    let elided = Lifetime::new("'__kitchen", Span::call_site());

    let mut receiver = None;
    let mut param_types = Vec::new();
    for input in &sig.inputs {
        match input {
            FnArg::Receiver(recv) => {
                let ty = match &recv.reference {
                    Some((_, lifetime)) => {
                        let lifetime = lifetime.clone().unwrap_or_else(|| elided.clone());
                        let mutability = &recv.mutability;
                        quote!(&#lifetime #mutability Self)
                    }
                    None => quote!(Self),
                };
                receiver = Some(Receiver {
                    ty: syn::parse2(ty).expect("a receiver type"),
                });
            }
            FnArg::Typed(PatType { ty, .. }) => {
                if contains_impl_trait(ty) {
                    return unsupported(ty.span(), "a function that takes `impl Trait`");
                }
                param_types.push((**ty).clone());
            }
        }
    }
    let is_method = receiver.is_some();
    let in_impl = is_method || args.associated;
    let borrows_receiver = matches!(&receiver, Some(r) if matches!(r.ty, Type::Reference(_)));

    let mut output = sig.output.clone();
    if borrows_receiver {
        NameElided { lifetime: &elided }.visit_return_type_mut(&mut output);
    }

    let mut lifetimes: Vec<Lifetime> = sig
        .generics
        .lifetimes()
        .map(|param| param.lifetime.clone())
        .collect();
    let receiver_uses_elided = receiver.as_ref().is_some_and(|r| {
        let ty = &r.ty;
        quote!(#ty).to_string().contains("'__kitchen")
    });
    if receiver_uses_elided {
        lifetimes.push(elided.clone());
    }
    let step_generics = if lifetimes.is_empty() {
        quote!()
    } else {
        quote!(<#(#lifetimes),*>)
    };

    let receiver_ty: Vec<&Type> = receiver.iter().map(|r| &r.ty).collect();

    let arg_names: Vec<Ident> = (0..param_types.len())
        .map(|i| format_ident!("__kitchen_arg_{}", i))
        .collect();
    let this = format_ident!("__kitchen_this");
    let receiver_param: Vec<TokenStream> =
        receiver_ty.iter().map(|ty| quote!(#this: #ty)).collect();
    let receiver_arg: Vec<&Ident> = receiver.iter().map(|_| &this).collect();
    let call_path = |ident: &Ident| {
        if in_impl {
            quote!(Self::#ident)
        } else {
            quote!(#ident)
        }
    };

    let cfgs = cfg_attrs(&item.attrs);
    let versions = &args.versions;
    let mask = versions.iter().map(|version| {
        let index = &version.index;
        quote!((1u64 << #index))
    });

    let steps = versions.iter().enumerate().map(|(k, version)| {
        let step = step_name(k);
        let next = if k + 1 == versions.len() {
            call_path(&core_name)
        } else {
            call_path(&step_name(k + 1))
        };
        let index = &version.index;
        let path = &version.path;
        quote! {
            #(#cfgs)*
            #[doc(hidden)]
            #[allow(non_snake_case, clippy::too_many_arguments)]
            fn #step #step_generics(#(#receiver_param,)* #(#arg_names: #param_types),*) #output {
                if crate::kitchen::is_active(#index) {
                    #path(#(#receiver_arg,)* #(#arg_names,)* #next, crate::kitchen::get_variant(#index))
                } else {
                    #next(#(#receiver_arg,)* #(#arg_names),*)
                }
            }
        }
    });

    let mut core = item.clone();
    core.sig.ident = core_name.clone();
    core.sig.abi = None;
    core.vis = syn::Visibility::Inherited;
    core.attrs.retain(is_kept_on_core);
    core.attrs.push(syn::parse_quote!(#[doc(hidden)]));
    core.attrs.push(syn::parse_quote!(#[allow(non_snake_case)]));

    let mut dispatcher = item.clone();
    let mut position = 0;
    for input in dispatcher.sig.inputs.iter_mut() {
        match input {
            FnArg::Receiver(recv) => {
                if recv.reference.is_none() {
                    recv.mutability = None;
                }
            }
            FnArg::Typed(pat_type) => {
                *pat_type.pat = Pat::Ident(PatIdent {
                    attrs: Vec::new(),
                    by_ref: None,
                    mutability: None,
                    ident: arg_names[position].clone(),
                    subpat: None,
                });
                position += 1;
            }
        }
    }
    let self_arg: Vec<TokenStream> = receiver.iter().map(|_| quote!(self)).collect();
    let core_call = call_path(&core_name);
    let first_step = call_path(&step_name(0));
    dispatcher.block = syn::parse_quote!({
        if crate::kitchen::is_any_active(0 #(| #mask)*) {
            #first_step(#(#self_arg,)* #(#arg_names),*)
        } else {
            #core_call(#(#self_arg,)* #(#arg_names),*)
        }
    });

    quote! {
        #core
        #(#steps)*
        #dispatcher
    }
}

fn contains_impl_trait(ty: &Type) -> bool {
    struct Find(bool);
    impl<'ast> syn::visit::Visit<'ast> for Find {
        fn visit_type_impl_trait(&mut self, _: &'ast syn::TypeImplTrait) {
            self.0 = true;
        }
    }
    let mut find = Find(false);
    syn::visit::Visit::visit_type(&mut find, ty);
    find.0
}
